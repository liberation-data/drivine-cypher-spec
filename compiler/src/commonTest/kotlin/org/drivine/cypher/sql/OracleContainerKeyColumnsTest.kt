package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, the keys a list or a map the statement makes is grouped, counted once and numbered by, by its numbers' values, are
 * read of columns where Oracle allows no subquery (ORA-22818): a `GROUP BY`, `count(DISTINCT …)`'s aggregate, and a `UNION`'s
 * and `collect(DISTINCT …)`'s `PARTITION BY` (liberation-data/drivine-cypher-spec#587). They are the same keys of the same
 * values, worked out where the rows are. A value of a kind the statement doesn't know is keyed where it is read, as before, and
 * so is a statement that writes; Postgres and SQLite as before.
 */
class OracleContainerKeyColumnsTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    /** Whether [sql] writes a list's or a map's key out: its text, or the hash of it. */
    private fun keyed(sql: String) = "STANDARD_HASH(" in sql || "JSON_SERIALIZE(" in sql

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    private fun partitions(sql: String) = Regex("""PARTITION BY (.*?) ORDER BY """).findAll(sql).map { it.groupValues[1] }.toList()

    /** The lines of [sql] that count a value once each. */
    private fun counts(sql: String) = sql.lines().filter { "count(DISTINCT" in it }

    /** The view a `count(DISTINCT …)` of a list or a map reads its keys of. */
    private val countView = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)t\.v, \1t\.e, NULLIF\(STANDARD_HASH\(""")

    @Test
    fun aDistinctWhoseOrderIsSeenIsGroupedByKeyColumnsOfItsRows() {
        for (cypher in listOf(
            "MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            "UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN DISTINCT l",
            // Not grouped where its rows are, as its item holds a subquery.
            "UNWIND [1, 1, 2] AS k RETURN DISTINCT [x IN [k, 0.0/0.0] | x] AS l ORDER BY l[0]",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val keys = groupBy(sql)
            assertTrue(Regex("""^GROUP BY (q\d+)\.c1h1, \1\.c1h2\b""").containsMatchIn(keys) && !keyed(keys), "$cypher: $sql")
            // Worked out where the rows are, as the group wrote them out over the item's column before.
            assertTrue(Regex("""NULLIF\(STANDARD_HASH\(REGEXP_REPLACE\(JSON_SERIALIZE\(.* AS c1h1,""").containsMatchIn(sql), "$cypher: $sql")
            assertTrue(Regex("""CASE WHEN JSON_SERIALIZE\(.* RETURNING VARCHAR2\(32767\) ORDERED EXTENDED NULL ON ERROR\) IS NULL THEN .* END AS c1h2""").containsMatchIn(sql), "$cypher: $sql")
            // Read by the group alone, not carried out of it.
            assertFalse(Regex("""MIN\(q\d+\.c1h""").containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun countDistinctOfAListOrAMapReadsTheColumnsOfAViewBesideTheRows() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN n.s AS s, count(DISTINCT {a: n.k}) AS c",
            "UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN count(DISTINCT l)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val gk = countView.find(sql)?.groupValues?.get(1)
            assertTrue(gk != null && counts(sql).single().contains("(count(DISTINCT $gk.h) + count(DISTINCT CASE WHEN $gk.e IS NULL THEN $gk.v END))"), "$cypher: $sql")
            assertFalse(keyed(counts(sql).single()), "$cypher: $sql")
        }
    }

    @Test
    fun aCompilerReusedReadsTheViewsOfTheStatementItCompilesAlone() {
        // The views a compiler keeps the names of are another statement's, after it: a count's, a group's, both.
        val statements = listOf(
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN [n.k] AS l, count(*) AS c",
            "MATCH (n:K) RETURN [n.s] AS l, count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) OPTIONAL MATCH (n)-->(m:K) RETURN [n.k] AS l, count(DISTINCT [m.k]) AS c",
        )
        for (first in statements) for (next in statements) {
            val reused = OracleCypherCompiler("g", true, true, emptySet())
            reused.compile(first, emptyMap())
            assertEquals(OracleCypherCompiler("g", true, true, emptySet()).compile(next, emptyMap()).sql, reused.compile(next, emptyMap()).sql, "$first, then $next")
        }
    }

    @Test
    fun countDistinctOfAListOrAMapIsKeyedAsBeforeWhereNoViewIsJoined() {
        for (cypher in listOf(
            // Beside a variable-length walk, where a sort's view is joined to none either.
            "MATCH (a:K)-[*1..2]->(b:K) RETURN count(DISTINCT [b.k]) AS c",
            // With no rows to join it beside.
            "RETURN count(DISTINCT [1.0e-200]) AS c",
            // A list that holds a subquery.
            "MATCH (n:K) RETURN count(DISTINCT [(n)-->(m) | m.k]) AS c",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertFalse(countView.containsMatchIn(sql), "$cypher: $sql")
            assertTrue("(count(DISTINCT NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(" in sql, "$cypher: $sql")
        }
        // In a statement that writes, which keys such values by their JSON.
        val written = compiler.compile("MATCH (n:K) CREATE (:X) RETURN count(DISTINCT [n.k]) AS c", emptyMap()).sql
        assertFalse(countView.containsMatchIn(written) || "STANDARD_HASH" in written, written)
    }

    @Test
    fun aUnionNumbersItsRowsByKeyColumnsEachQueryWorksOut() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "MATCH (n:K) RETURN [n.k] AS l, n.s AS s UNION MATCH (m:K) RETURN [m.k] AS l, m.s AS s",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "CALL { MATCH (n:K) RETURN [n.k] AS l, n.s AS s UNION MATCH (m:K) RETURN [m.k] AS l, m.s AS s } RETURN l, s",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            val read = partitions(sql)
            assertTrue(read.isNotEmpty() && read.all { keys -> keys.split(", ").all { Regex("""u\.\w+""").matches(it) } }, "$cypher: $sql")
            assertTrue(Regex(""" AS \w*k1\b""").containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun collectDistinctNumbersItsItemsByKeyColumnsOfAViewOverThem() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
            "MATCH (n:K) RETURN collect(DISTINCT n.k) AS c",
            "UNWIND [{a: 1.0e200}, {a: -1.0e200}] AS m RETURN collect(DISTINCT m)",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("FROM (SELECT /*+ NO_MERGE */ e.item_no, e.item, " in sql, "$cypher: $sql")
            val read = partitions(sql)
            assertTrue(read.isNotEmpty() && read.all { keys -> keys.split(", ").all { Regex("""k\.k\d+""").matches(it) } }, "$cypher: $sql")
        }
    }

    @Test
    fun aValueOfAKindTheStatementDoesNotKnowIsKeyedWhereItIsReadAsBefore() {
        // A view beside each row cost a group of scalars about twice as long (drivine-cypher-spec#598), so these stay as they are.
        for (cypher in listOf("MATCH (n:K) RETURN n.l AS l, count(*) AS c", "MATCH (n:K) RETURN DISTINCT n.l AS l")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("IN ('array', 'object') THEN NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(" in groupBy(sql), "$cypher: $sql")
            assertFalse("LATERAL (SELECT /*+ NO_MERGE */ gk" in sql, "$cypher: $sql")
        }
        val counted = compiler.compile("MATCH (n:K) RETURN count(DISTINCT n.l) AS c", emptyMap()).sql
        assertTrue("count(DISTINCT NULLIF(STANDARD_HASH(REGEXP_REPLACE(JSON_SERIALIZE(CASE WHEN " in counted, counted)
        assertFalse("LATERAL (SELECT /*+ NO_MERGE */ gk" in counted, counted)
    }

    @Test
    fun postgresAndSqliteKeyAsBefore() {
        for (cypher in listOf(
            "MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
        )) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertFalse("NO_MERGE" in sql || Regex("""\bc1h\d|\bu\.(\w+_)?k\d|\bk\.k\d|\bgk\d""").containsMatchIn(sql), "$cypher: $sql")
            }
        }
    }
}
