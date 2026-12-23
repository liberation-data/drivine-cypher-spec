package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.OracleRowsNumbered
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Where a projection groups its rows by a key that may be a number, and nothing else reads it of its group's first row, the rows
 * are numbered first, as they come, in a `WITH *` of their own, and each such key read of its group's first row by that number,
 * as Neo4j keeps the first row's kind (drivine-cypher-spec#721): on Postgres the groups #683 doesn't group by their keys' texts
 * first, on Oracle every one. Not where the projection would group nothing, nor on SQLite.
 */
class RowsNumberedFirstTest {

    private val postgres = PostgresCypherCompiler("g")
    private val oracle = OracleCypherCompiler("g")

    /** Whether [sql] groups its rows first by a key's text (drivine-cypher-spec#683), as `TextGroupedFirstTest` tells it. */
    private fun textGrouped(sql: String) = Regex("""(GROUP BY|SELECT DISTINCT) CAST\(NULLIF\(CAST\(""").containsMatchIn(sql)

    /**
     * That [sql]'s first item, `c1`, is read of its group's first row by the rows' number: the least of the number padded before
     * the key's text, the number the column of a `WITH *` that numbers the rows (`ROW_NUMBER()`), which no `GROUP BY` holds.
     */
    private fun assertKeyReadOfFirstRow(sql: String, cypher: String) {
        val pick = Regex("""min\(lpad\(CAST\(CASE WHEN jsonb_typeof\((w\d+)\.(c\d+)\) = 'number' THEN .*? \|\| COALESCE\(CAST\(\1\.c1 AS text\)""").find(sql)
        assertTrue(pick != null, "$cypher\n$sql")
        val (w, number) = pick!!.destructured
        assertTrue(sql.lines().any { "ROW_NUMBER() OVER (" in it && Regex(""" AS $number,?$""").containsMatchIn(it) }, "$cypher\n$sql")
        assertTrue(sql.lines().filter { it.trim().startsWith("GROUP BY ") }.none { "$w.$number" in it }, "$cypher\n$sql")
        // Not read of any row of its group, as before.
        assertFalse(Regex("""\(array_agg\($w\.c1\)\)\[1\]""").containsMatchIn(sql), "$cypher\n$sql")
    }

    @Test
    fun `Postgres numbers the rows of a group it doesn't group by its key's text first, and reads the key of its first row`() {
        val nan = mapOf("l" to listOf(Double.NaN, 1.0))
        listOf(
            // A collect of rows that come in an order, an UNWIND's.
            "UNWIND [1.0, 1, 2, 2.0] AS x WITH x, collect(x) AS c RETURN toString(x) AS t, size(c) AS n ORDER BY t",
            // A DISTINCT aggregate other than count(DISTINCT …).
            "UNWIND [1.0, 1, 2, 2.0] AS x WITH x, sum(DISTINCT x) AS s RETURN toString(x) AS t ORDER BY t",
            // A key that may be NaN, which is equal to nothing.
            "UNWIND \$l AS x WITH x, count(*) AS c RETURN x, c",
            // A collect of nodes.
            "MATCH (a:A) WITH a.v AS v, collect(a) AS c RETURN v, size(c)",
            // An aggregate of an aggregate.
            "MATCH (a:A) RETURN a.n AS k, sum(count(*)) AS c",
        ).forEach { cypher ->
            val sql = postgres.compile(cypher, if ("\$l" in cypher) nan else emptyMap()).sql
            assertFalse(textGrouped(sql), "$cypher\n$sql")
            assertKeyReadOfFirstRow(sql, cypher)
        }
    }

    @Test
    fun `a star's group numbers its rows, and gives its items, not their number`() {
        // A star groups by each variable: `1.0` then `1` was `1` on Oracle and any row's on Postgres. Numbered, it gives the
        // items it gave before, the star's variables then those named, not the column of the rows' number (drivine-cypher-spec#721).
        listOf(
            "UNWIND [1.0, 1] AS x WITH *, count(*) AS c RETURN toString(x) AS t, c" to "JSON_ARRAY(p7.c1, p7.c2 NULL ON NULL RETURNING JSON) AS result",
            "MATCH (a:A) WITH a.v AS v, a WITH *, collect(a) AS c RETURN v, size(c)" to "JSON_ARRAY(p11.c1, p11.c2 NULL ON NULL RETURNING JSON) AS result",
        ).forEach { (cypher, result) ->
            val sql = oracle.compile(cypher, emptyMap()).sql
            val numbered = OracleRowsNumbered.numbered(sql)
            assertTrue(numbered != null, "$cypher\n$sql")
            assertTrue(OracleRowsNumbered.keepsOnlyBy(sql, OracleRowsNumbered.number(numbered!!.column)), "$cypher\n$sql")
            assertTrue(result in sql, "$cypher\n$sql")
            // The star's projection reads the number only in its KEEPs: no item of it is the number's column.
            assertFalse(Regex("""\b${Regex.escape(numbered.column)} AS c\d+""").containsMatchIn(sql), "$cypher\n$sql")
        }
        val cypher = "UNWIND [1.0, 1] AS x WITH *, count(*) AS c RETURN toString(x) AS t, c"
        val sql = postgres.compile(cypher, emptyMap()).sql
        assertKeyReadOfFirstRow(sql, cypher)
        assertTrue(Regex("""json_build_array\(p(\d+)\.c1, p\1\.c2\) AS result""").containsMatchIn(sql), sql)
        // A DISTINCT of a star, ordered, is a GROUP BY on Oracle: its key, too, is read of its group's first row.
        val distinct = oracle.compile("UNWIND [1.0, 1] AS x WITH DISTINCT * ORDER BY x RETURN toString(x)", emptyMap()).sql
        val first = OracleRowsNumbered.numbered(distinct)
        assertTrue(first != null && OracleRowsNumbered.keepsOnlyBy(distinct, OracleRowsNumbered.number(first.column)), distinct)
    }

    @Test
    fun `a key whose kind the statement knows, and SQLite's, number no rows`() {
        listOf(
            "MATCH (a:A) WITH toString(a.v) AS v, collect(a) AS c RETURN v, size(c)",
            "UNWIND [1, 2, 1] AS x WITH x, collect(x) AS c RETURN x, c",
            "UNWIND [1, 2, 1] AS x WITH x, sum(DISTINCT x) AS s RETURN x, s",
        ).forEach { cypher ->
            val sql = postgres.compile(cypher, emptyMap()).sql
            assertFalse("ROW_NUMBER()" in sql || "lpad(" in sql, "$cypher\n$sql")
        }
        // SQLite keeps no first row's kind of a group: its keys are read as before.
        listOf(
            "UNWIND [1.0, 1, 2, 2.0] AS x WITH x, collect(x) AS c RETURN toString(x) AS t, size(c) AS n ORDER BY t",
            "MATCH (a:A) WITH a.v AS v, collect(a) AS c RETURN v, size(c)",
            "MATCH (a:A) WITH a.n AS k, count(*) AS c RETURN k, c",
        ).forEach { cypher ->
            val sql = SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql
            assertFalse("ROW_NUMBER()" in sql, "$cypher\n$sql")
        }
    }

    @Test
    fun `rows project wouldn't group are numbered none`() {
        listOf(
            // A procedure's rows, labels, texts: its DISTINCT is a SELECT DISTINCT.
            "CALL db.labels() YIELD label RETURN label",
            // Rows that read no source, one row, whose first is itself.
            "WITH 1.0 AS x, count(*) AS c RETURN x, c",
            "UNWIND [1, 1.0] AS r CALL (r) { WITH DISTINCT r RETURN r AS j UNION WITH DISTINCT r RETURN r * 10 AS j } RETURN j",
            // A DISTINCT that numbers its rows itself, in the order it sees, or that holds a parameter.
            "MATCH (n:K) WITH n ORDER BY n.i RETURN DISTINCT n.k LIMIT 3",
            "MATCH (n:K) RETURN DISTINCT n.k, \$p AS x",
            // A DISTINCT whose item holds a subquery, which no GROUP BY keys: it numbers its rows itself, and reads each key by that.
            "MATCH (a:A) RETURN DISTINCT a.v AS v, COUNT { (a)-->() } AS c",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher, mapOf("p" to 1)).sql
            if ("UNION" in cypher) {
                // Each DISTINCT, of the row the call is in, groups that row as it is, numbered none: only the first query's RETURN,
                // which reads the DISTINCT's rows, numbers them.
                assertEquals(2, Regex("""GROUP BY CASE WHEN JSON_VALUE\(u1\.item, """).findAll(sql).count(), "$cypher\n$sql")
                assertEquals(1, Regex("""JSON_SCALAR\(ROWNUM\)""").findAll(sql).count(), "$cypher\n$sql")
            } else {
                assertTrue(OracleRowsNumbered.numbered(sql) == null, "$cypher\n$sql")
                if ("COUNT {" in cypher) assertTrue(Regex("""KEEP \(DENSE_RANK FIRST ORDER BY q\d+\.rn\)""").containsMatchIn(sql), "$cypher\n$sql")
            }
        }
    }

    @Test
    fun `a DISTINCT ordered by an aggregate worked out first numbers only the rows of the group before it`() {
        // [aggregatesFirst] groups the rows first, numbered and each key read of its group's first row; the DISTINCT over the
        // groups, ordered by an `#aggregate…` no item is, is no GROUP BY ([project]'s `groupable`): it numbers its rows itself
        // (`ROWNUM AS rn`), and its rows were numbered once more for nothing (drivine-cypher-spec#721).
        listOf(
            "MATCH (a:A) RETURN DISTINCT a.v AS v ORDER BY size(collect(DISTINCT a.w))",
            "MATCH (a:A) RETURN DISTINCT a.v AS v ORDER BY max(a.w) + ': ' + max(a.x) + ' ' + max(a.y)",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher, emptyMap()).sql
            // One numbering as a WITH * of its own: the group's, whose key is read of its first row by it.
            val numbered = OracleRowsNumbered.numbered(sql)
            assertTrue(numbered != null, "$cypher\n$sql")
            assertTrue("KEEP (DENSE_RANK FIRST ORDER BY ${OracleRowsNumbered.number(numbered!!.column)})" in sql, "$cypher\n$sql")
            assertTrue(Regex("""\bROWNUM AS rn\b""").containsMatchIn(sql), "$cypher\n$sql")
        }
    }

    @Test
    fun `a subquery an order term holds numbers its own rows, and reads its keys of its own first rows`() {
        // The ORDER BY is compiled while the projection's rows are numbered: the COUNT { … }'s group is numbered too, and each of
        // its keys read by that number, not by the outer rows' (drivine-cypher-spec#721).
        val cypher = "MATCH (a:A) WITH a.v AS v, count(*) AS c ORDER BY COUNT { MATCH (b:B) WITH b.n AS m, count(*) AS q RETURN m } RETURN v, c"
        val sql = oracle.compile(cypher, emptyMap()).sql
        val numbers = Regex("""KEEP \(DENSE_RANK FIRST ORDER BY CASE WHEN DECODE\(JSON_VALUE\((w\d+\.c\d+), """).findAll(sql).map { it.groupValues[1] }.toSet()
        assertEquals(2, numbers.size, sql)
    }

    @Test
    fun `a subquery an aggregate holds numbers its own rows, not read by the number of the row it is in`() {
        // The COUNT { … } is compiled while the projection's rows are numbered, and reads them (`a`): its group's keys are read
        // of its own first rows, by its own rows' number, not by the number of the row it is in, which is one for all of its rows,
        // so kept the least NUMBER, 1 of 1.0 then 1, as before (drivine-cypher-spec#721).
        listOf(
            "MATCH (a:A) RETURN a.v AS v, sum(COUNT { MATCH (a)-->(b) WITH b.w AS w, count(*) AS q RETURN w }) AS s",
            "MATCH (a:A) RETURN a.v AS v, collect(COUNT { MATCH (a)-->(b) RETURN DISTINCT b.w }) AS s",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher, emptyMap()).sql
            val numbers = Regex("""KEEP \(DENSE_RANK FIRST ORDER BY CASE WHEN DECODE\(JSON_VALUE\((w\d+\.c\d+), """).findAll(sql).map { it.groupValues[1] }.toSet()
            assertEquals(2, numbers.size, "$cypher\n$sql")
            // The subquery's own number, of the rows it groups, is read inside it alone.
            val inner = sql.substring(sql.indexOf("(SELECT /*+ NO_COALESCE_SQ */ count(*)"))
            assertTrue(numbers.all { n -> Regex("""JSON_SCALAR\(ROWNUM\) AS ${n.substringAfter('.')}\b""").containsMatchIn(sql) }, "$cypher\n$sql")
            assertEquals(1, numbers.count { "ORDER BY CASE WHEN DECODE(JSON_VALUE($it, " in inner.substring(0, inner.indexOf(") q")) }, "$cypher\n$sql")
        }
    }

    @Test
    fun `a subquery in a subquery an aggregate holds numbers its own rows too, each read by its own rows' number`() {
        // Each of the three groups, the statement's, the COUNT { … }'s and the COUNT { … } in that, reads its keys by the number
        // of its own rows: read by the number of the row it is in, which orders none of its rows, the subqueries' groups were read
        // as the least NUMBER, 1 of 1.0 then 1, on Oracle (drivine-cypher-spec#721). Postgres works each subquery out first, in a
        // WITH * of its own, numbered as any other projection.
        val cypher = "MATCH (a:A) RETURN a.v AS v, collect(a) AS c, sum(COUNT { MATCH (a)-->(b) WITH b.w AS w, collect(b) AS q, " +
            "sum(COUNT { MATCH (b)-->(d) WITH d.n AS m, collect(d) AS r RETURN m }) AS z RETURN w }) AS s"
        val oracleSql = oracle.compile(cypher, emptyMap()).sql
        val oracleNumbers = Regex("""KEEP \(DENSE_RANK FIRST ORDER BY CASE WHEN DECODE\(JSON_VALUE\((w\d+\.c\d+), """).findAll(oracleSql).map { it.groupValues[1] }.toSet()
        assertEquals(3, oracleNumbers.size, oracleSql)
        val postgresSql = postgres.compile(cypher, emptyMap()).sql
        val postgresNumbers = Regex("""min\(lpad\(CAST\(CASE WHEN jsonb_typeof\((w\d+\.c\d+)\) = 'number'""").findAll(postgresSql).map { it.groupValues[1] }.toSet()
        assertEquals(3, postgresNumbers.size, postgresSql)
    }

    @Test
    fun `a subquery that groups rows of no source of its own reads no key by the number of the row it is in`() {
        // Its rows are numbered none ([rowsNumberedFirst] skips rows of no source, one row): its key is read as a group reads it,
        // not by the outer rows' number, which is in its scope but orders none of its rows (drivine-cypher-spec#721).
        val cypher = "MATCH (a:A) RETURN a.k AS k, sum(COUNT { WITH a.v AS x, count(*) AS c RETURN x }) AS s"
        val sql = oracle.compile(cypher, emptyMap()).sql
        val numbered = OracleRowsNumbered.numbered(sql)
        assertTrue(numbered != null, sql)
        val subqueries = sql.split("(SELECT /*+ NO_COALESCE_SQ */ count(*)").drop(1).map { it.substring(0, it.indexOf(") q")) }
        assertTrue(subqueries.isNotEmpty(), sql)
        assertTrue(subqueries.none { "KEEP (DENSE_RANK FIRST" in it }, sql)
        assertTrue(OracleRowsNumbered.keepsOnlyBy(sql, OracleRowsNumbered.number(numbered!!.column)), sql)
    }

    @Test
    fun `on Oracle a list or a map a group keys is its group's first row's`() {
        // Read of its key view's value ([containerKeyView]) by the rows' number, not its group's least JSON, which found [1] and
        // [1.0] equal and kept either (drivine-cypher-spec#721).
        listOf(
            "MATCH (a:A) RETURN [a.v, 1] AS l, count(*) AS c",
            "MATCH (a:A) RETURN {k: a.v} AS m, count(*) AS c",
            "MATCH (a:A) RETURN DISTINCT [a.v] AS l",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher, emptyMap()).sql
            val numbered = OracleRowsNumbered.numbered(sql)
            assertTrue(numbered != null, "$cypher\n$sql")
            val first = OracleRowsNumbered.number(numbered!!.column)
            assertTrue(Regex("""MIN\((gk\d+)\.v\) KEEP \(DENSE_RANK FIRST ORDER BY ${Regex.escape(first)}\) AS c1""").containsMatchIn(sql), "$cypher\n$sql")
            assertTrue(OracleRowsNumbered.keepsOnlyBy(sql, first), "$cypher\n$sql")
        }
    }

    @Test
    fun `a group over a UUID made first carries it through the rows' numbering`() {
        // The rows are numbered in a WITH * of their own, whose star gives no UUID made first: carried by name, the group's
        // key toUpper(randomUUID()) reads it, and was refused as not defined (drivine-cypher-spec#721). An aggregate's argument
        // calls none, refused as in Neo4j.
        listOf(
            "UNWIND [1.0, 1] AS x WITH x, toUpper(randomUUID()) AS id, count(*) AS c RETURN x, id, c",
            "UNWIND [1.0, 1] AS x WITH x, [randomUUID()] AS l, count(*) AS c RETURN x, c",
            "UNWIND [1.0, 1] AS x CALL (x) { UNWIND [1.0, 1] AS y WITH y, toUpper(randomUUID()) AS id, count(*) AS c RETURN y, c } RETURN x, y, c",
        ).forEach { cypher ->
            val oracleSql = oracle.compile(cypher, emptyMap()).sql
            val numbered = OracleRowsNumbered.numbered(oracleSql)
            assertTrue(numbered != null && OracleRowsNumbered.keepsOnlyBy(oracleSql, OracleRowsNumbered.number(numbered.column)), "$cypher\n$oracleSql")
            val postgresSql = postgres.compile(cypher, emptyMap()).sql
            assertTrue("min(lpad(" in postgresSql, "$cypher\n$postgresSql")
        }
    }

    @Test
    fun `every grouping of a key that may hold a number reads it of its group's first row, and gives only its items`() {
        // Each of {a group, a DISTINCT} x {a star, its items} x {rows in an order, rows in none} x {a number, a list holding one,
        // a map holding one}, on Oracle and Postgres: the key is read of its group's first row, by the rows' number, and the
        // result is the items alone, no number beside them (drivine-cypher-spec#721).
        val keys = listOf(
            "[1.0, 1]" to "a.v",
            "[[1.0], [1]]" to "[a.v]",
            "[{k: 1.0}, {k: 1}]" to "{k: a.v}",
        )
        for ((list, property) in keys) for (ordered in listOf(true, false)) for (star in listOf(true, false)) for (distinct in listOf(true, false)) {
            val rows = if (ordered) "UNWIND $list AS x" else "MATCH (a:A) WITH $property AS x"
            val item = if (star) "*" else "x"
            val cypher = if (distinct) "$rows WITH DISTINCT $item RETURN x" else "$rows WITH $item, count(*) AS c RETURN x, c"
            val result = if (distinct) Regex("""^SELECT p\d+\.c1 AS result$""") else Regex("""^SELECT JSON_ARRAY\(p\d+\.c1, p\d+\.c2 NULL ON NULL RETURNING JSON\) AS result$""")
            val oracleSql = oracle.compile(cypher, emptyMap()).sql
            assertTrue(result.matches(oracleSql.lines().first()), "$cypher\n$oracleSql")
            assertTrue(Regex("""KEEP \(DENSE_RANK FIRST ORDER BY""").containsMatchIn(oracleSql), "$cypher\n$oracleSql")
            // The group's least NUMBER or JSON, by which `1.0` then `1` gave `1`, is read of no key.
            assertFalse(Regex("""\bMIN\((?!.*KEEP)""").containsMatchIn(oracleSql.lines().filter { " AS c1" in it }.joinToString("\n") { it.substringBefore(" AS c1") }), "$cypher\n$oracleSql")
            val postgresSql = postgres.compile(cypher, emptyMap()).sql
            val postgresResult = if (distinct) Regex("""^SELECT p\d+\.c1 AS result$""") else Regex("""^SELECT json_build_array\(p\d+\.c1, p\d+\.c2\) AS result$""")
            assertTrue(postgresResult.matches(postgresSql.lines().first()), "$cypher\n$postgresSql")
            assertTrue("min(lpad(" in postgresSql, "$cypher\n$postgresSql")
            assertFalse(Regex("""\(array_agg\([a-z]+\d+\.c1\)\)\[1\]""").containsMatchIn(postgresSql), "$cypher\n$postgresSql")
        }
    }

    @Test
    fun `a number key read of its group's first row beside a relationship the statement made and deleted`() {
        // One grouped select list holds both: the key `x`, read by the rows' number (#721), and the relationship `r`, grouped by its
        // columns alone, with no mark that the statement made it (#640's, gone with #899). Each row makes its own relationship, so
        // a group is one row, and `x` is its own kind there, as Neo4j gives it.
        val cypher = "UNWIND [1.0, 1] AS x MATCH (a:A) CREATE (a)-[r:T]->(a) DELETE r WITH x, r, count(*) AS c RETURN x, c"
        val postgresSql = postgres.compile(cypher, emptyMap()).sql
        assertFalse("_made" in postgresSql, postgresSql)
        assertTrue(Regex("""min\(lpad\(CAST\(CASE WHEN jsonb_typeof\(w\d+\.c4\) = 'number'""").containsMatchIn(postgresSql), postgresSql)
        assertTrue("ROW_NUMBER() OVER (ORDER BY r8.item_no)) AS c4" in postgresSql, postgresSql)
        val oracleSql = oracle.compile(cypher, emptyMap()).sql
        assertFalse("_made" in oracleSql, oracleSql)
        assertTrue(Regex("""KEEP \(DENSE_RANK FIRST ORDER BY CASE WHEN DECODE\(JSON_VALUE\(w\d+\.c4""").containsMatchIn(oracleSql), oracleSql)
        assertTrue("ROW_NUMBER() OVER (ORDER BY r8.item_no)) AS c4" in oracleSql, oracleSql)
        // Two groups, each of one row, each `x` of its own kind.
        assertEquals("[[1.0,1], [1,1]]", SqliteStore().use { store -> store.run("CREATE (:A)"); store.run(cypher) })
    }
}
