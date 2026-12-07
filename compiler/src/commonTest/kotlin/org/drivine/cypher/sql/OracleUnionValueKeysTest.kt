package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `UNION`, in `CALL { … }` and `COUNT { … }` too, and `collect(DISTINCT …)` on Oracle keep an item that may be a number by its
 * double and exact key, not led by its JSON, which Oracle compares through a decimal `NUMBER` and so kept the integer 2^53 apart
 * from the float 2^53; the value given worked out of its group's first row, no JSON aggregated (liberation-data/drivine-cypher-spec#547).
 * A list or a map is compared by its JSON, as before (drivine-cypher-spec#582), and so is every item on Postgres and SQLite.
 */
class OracleUnionValueKeysTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    private fun double(json: String, path: String = "$") = "JSON_VALUE($json, '$path' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    private fun big(json: String, path: String = "$") =
        "CASE WHEN JSON_VALUE($json, '$path.type()') = 'number' THEN JSON_VALUE($json, '$path' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END"

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    private val union = Regex("\\n\\s*UNION\\n")

    @Test
    fun aUnionKeysANumberByItsValueAloneAndWorksOutTheFirstRowsValue() {
        // writes.yaml, "#547's UNION and collect(DISTINCT)": the integer 2^53 once with the float 2^53, which the JSON, led by,
        // kept apart; no JSON aggregated.
        val sql = compiler.compile("RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k", emptyMap()).sql
        val d = double("u.result")
        assertTrue(groupBy(sql).startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.result END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND "), sql)
        val first = "MIN(${big("u.result")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n)"
        assertTrue(
            "SELECT COALESCE(CASE WHEN $d IS NULL THEN u.result END, CASE WHEN $d IS NOT NULL THEN CASE WHEN $first IS NOT NULL " +
                "THEN JSON_SCALAR($first) ELSE JSON_SCALAR($d) END END) AS result, MIN(u.part * 1000000000.0 + u.n) AS k" in sql,
            sql,
        )
        assertFalse("MIN(u.result)" in sql || "GROUP BY u.result" in sql || "FUNCTION" in sql, sql)
    }

    @Test
    fun aValueOfOpenKindIsKeyedAsANumberAndElseByItsJson() {
        // A list or a map n.k holds is no number, its double null: keyed by its JSON, as before (drivine-cypher-spec#582).
        val sql = compiler.compile("MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k", emptyMap()).sql
        val d = double("u.result")
        assertTrue(groupBy(sql).startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.result END, $d, "), sql)
        assertTrue("SELECT COALESCE(CASE WHEN $d IS NULL THEN u.result END, CASE WHEN $d IS NOT NULL THEN CASE WHEN MIN(" in sql, sql)
    }

    @Test
    fun aRowOfSeveralIsKeyedItemByItemAndGivesItsFirstRowsResult() {
        val sql = compiler.compile("RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b", emptyMap()).sql
        // Each item's keys read at its place: the number's by its path, the text by its JSON.
        val a = "JSON_QUERY(u.result, '$[0]' RETURNING JSON)"
        val b = "JSON_QUERY(u.result, '$[1]' RETURNING JSON)"
        val d = double("u.result", "$[0]")
        val groupBy = groupBy(sql)
        assertTrue(groupBy.startsWith("GROUP BY CASE WHEN $d IS NULL THEN $a END, $d, ") && groupBy.endsWith(", $b"), sql)
        assertTrue("SELECT MIN(u.result) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) AS result" in sql, sql)
    }

    @Test
    fun aCalledUnionOfSeveralColumnsKeysEachNumberColumnByItsValue() {
        // In CALL { … }, each column its own: the number's keyed by its value and worked out of its group's first row, the text's
        // a key as it is.
        val sql = compiler.compile("CALL { RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b } RETURN a, b", emptyMap()).sql
        val read = Regex("""SELECT COALESCE\(CASE WHEN JSON_VALUE\(u\.(\w+), .*\) AS (\w+), u\.(\w+), MIN\(u\.part \* 1000000000\.0 \+ u\.n\) AS first_row""").find(sql)
        assertTrue(read != null && read.groupValues[1] == read.groupValues[2], sql)
        val (a, b) = read!!.groupValues[1] to read.groupValues[3]
        val d = double("u.$a")
        val groupBy = sql.lines().single { it.trim().startsWith("GROUP BY CASE WHEN $d ") }.trim()
        assertTrue(groupBy.startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.$a END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND ") && groupBy.endsWith(", u.$b"), sql)
        assertTrue("MIN(${big("u.$a")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n)" in read.value && !union.containsMatchIn(sql), sql)
    }

    @Test
    fun aUnionInACountGivesTheGroupsLeastNumber() {
        // No order is seen: worked out of its keys, the least NUMBER of its group, as a group's item is.
        val sql = compiler.compile("RETURN COUNT { RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k }", emptyMap()).sql
        assertTrue("THEN CASE WHEN MIN(${big("u.result")}) IS NOT NULL THEN JSON_SCALAR(MIN(${big("u.result")}))" in sql && !union.containsMatchIn(sql), sql)
        // Of a row of several, keyed item by item, so the result, no key, is read as any row's of its group.
        val row = compiler.compile("RETURN COUNT { RETURN 9007199254740992 AS a, 'x' AS b UNION RETURN 9007199254740992.0 AS a, 'x' AS b }", emptyMap()).sql
        val d = double("u.result", "$[0]")
        assertTrue("SELECT MIN(u.result) AS result FROM (" in row && !union.containsMatchIn(row), row)
        assertTrue(groupBy(row).startsWith("GROUP BY CASE WHEN $d IS NULL THEN JSON_QUERY(u.result, '$[0]' RETURNING JSON) END, $d, ") &&
            groupBy(row).endsWith(", JSON_QUERY(u.result, '$[1]' RETURNING JSON)"), row)
    }

    @Test
    fun collectDistinctKeepsANumberByItsValueAlone() {
        val d = double("e.item")
        for (cypher in listOf("UNWIND [9007199254740992, 9007199254740992.0, 9007199254740993] AS x RETURN collect(DISTINCT x)", "MATCH (n:K) RETURN collect(DISTINCT n.k)")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue("PARTITION BY CASE WHEN $d IS NULL THEN e.item END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND " in sql, "$cypher: $sql")
        }
    }

    @Test
    fun aListOrAMapIsComparedByItsJsonAsBefore() {
        // drivine-cypher-spec#582: a known list or map is grouped by the result, collect(DISTINCT …) of them partitioned by the
        // item, and no function is declared.
        for (cypher in listOf(
            "RETURN [1.0e-200] AS k UNION RETURN [0] AS k",
            "RETURN {a: 1.0e200} AS k UNION RETURN {a: -1.0e200} AS k",
        )) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertEquals("GROUP BY u.result", groupBy(sql), sql)
            assertTrue("SELECT u.result, MIN(" in sql && "KEEP" !in sql && "FUNCTION" !in sql, "$cypher: $sql")
        }
        for (cypher in listOf("RETURN COUNT { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }", "CALL { RETURN [1.0e-200] AS k UNION RETURN [0] AS k } RETURN count(*)")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(union.containsMatchIn(sql) && "GROUP BY" !in sql && "FUNCTION" !in sql, "$cypher: $sql")
        }
        val lists = compiler.compile("UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN collect(DISTINCT l)", emptyMap()).sql
        assertTrue("ROW_NUMBER() OVER (PARTITION BY e.item ORDER BY e.item_no)" in lists && "FUNCTION" !in lists, lists)
    }

    @Test
    fun noValueGivenPutsAnAggregatesJsonBesideAColumnsOrJsonScalars() {
        // Oracle refuses a COALESCE of a column's or JSON_SCALAR's JSON beside an aggregate's (ORA-00932, JSON incompatible with JSON).
        listOf(
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "RETURN COUNT { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k }",
            "CALL { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k } RETURN k",
            "RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k",
            "UNWIND [{a: null}] AS x RETURN x.a AS v UNION RETURN null AS v",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher, emptyMap()).sql
            Regex("""COALESCE\(.*""").findAll(sql).forEach { m ->
                assertFalse(Regex("""M(IN|AX)\(u\.\w+\)""").containsMatchIn(m.value), "$cypher: $sql")
            }
        }
    }

    @Test
    fun postgresAndSqliteCompareAsBefore() {
        assertEquals("GROUP BY u.result", groupBy(PostgresCypherCompiler("g").compile("RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k", emptyMap()).sql))
        for (cypher in listOf("RETURN [1.0e-200] AS k UNION RETURN [0] AS k", "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k")) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertTrue("KEEP (DENSE_RANK" !in sql && "BINARY_DOUBLE" !in sql, "$cypher: $sql")
            }
        }
    }
}
