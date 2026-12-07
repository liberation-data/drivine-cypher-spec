package org.drivine.cypher.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A `UNION`, in `CALL { … }` and `COUNT { … }` too, and `collect(DISTINCT …)` on Oracle keep an item by its value: a number by
 * its double and exact key, not led by its JSON, which Oracle compares through a decimal `NUMBER` (the integer 2^53 apart from
 * the float 2^53), and a list or a map by `cy_value_key`, each number in it by its value (`[1.0e-200]` apart from `[0]`, `[1]`
 * one with `[1.0]`), where the item may be one; the value given worked out of its group's first row
 * (liberation-data/drivine-cypher-spec#547). An item the statement knows to be neither is compared as before, and so is every
 * item on Postgres and SQLite.
 */
class OracleUnionValueKeysTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    private fun double(json: String, path: String = "$") = "JSON_VALUE($json, '$path' RETURNING BINARY_DOUBLE NULL ON ERROR TYPE(STRICT))"

    private fun big(json: String, path: String = "$") =
        "CASE WHEN JSON_VALUE($json, '$path.type()') = 'number' THEN JSON_VALUE($json, '$path' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) END"

    private fun kind(json: String) = "JSON_VALUE($json, '$.type()')"

    private fun groupBy(sql: String) = sql.lines().single { it.trim().startsWith("GROUP BY ") }.trim()

    private val union = Regex("\\n\\s*UNION\\n")

    private val declared = "FUNCTION cy_value_key(cy_x JSON) RETURN VARCHAR2 IS"

    @Test
    fun aUnionKeysANumberByItsValueAloneAndWorksOutTheFirstRowsValue() {
        // writes.yaml, "#547's UNION and collect(DISTINCT)": the integer 2^53 once with the float 2^53, which the JSON, led by,
        // kept apart; no JSON aggregated, and no value key where the item is a number or no list or map.
        val sql = compiler.compile("RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k", emptyMap()).sql
        val d = double("u.result")
        assertTrue(groupBy(sql).startsWith("GROUP BY CASE WHEN $d IS NULL THEN u.result END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND "), sql)
        val first = "MIN(${big("u.result")}) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n)"
        assertTrue(
            "SELECT COALESCE(CASE WHEN $d IS NULL THEN u.result END, CASE WHEN $d IS NOT NULL THEN CASE WHEN $first IS NOT NULL " +
                "THEN JSON_SCALAR($first) ELSE JSON_SCALAR($d) END END) AS result, MIN(u.part * 1000000000.0 + u.n) AS k" in sql,
            sql,
        )
        assertFalse("MIN(u.result)" in sql || "cy_value_key" in sql || "GROUP BY u.result" in sql, sql)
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
        assertTrue("SELECT MIN(u.result) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) AS result" in sql && "cy_value_key" !in sql, sql)
    }

    @Test
    fun aUnionKeysAListOrAMapByItsValueKey() {
        for (cypher in listOf("RETURN [1.0e-200] AS k UNION RETURN [0] AS k", "RETURN {a: 1.0e200} AS k UNION RETURN {a: -1.0e200} AS k")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertEquals("GROUP BY cy_value_key(u.result)", groupBy(sql), sql)
            assertTrue("SELECT MIN(u.result) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) AS result" in sql, sql)
            assertTrue(sql.startsWith("WITH\n$declared") && Regex.escape(declared).toRegex().findAll(sql).count() == 1, sql)
        }
        // Lists of texts hold no number: by the result, as before.
        val texts = compiler.compile("RETURN ['a'] AS k UNION RETURN ['b'] AS k", emptyMap()).sql
        assertTrue(groupBy(texts) == "GROUP BY u.result" && "cy_value_key" !in texts, texts)
    }

    @Test
    fun aValueOfOpenKindIsKeyedAsANumberOrAsAListOrAMapByItsKind() {
        val sql = compiler.compile("MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k", emptyMap()).sql
        val d = double("u.result")
        val kind = kind("u.result")
        assertTrue(
            groupBy(sql).startsWith(
                "GROUP BY CASE WHEN $d IS NULL AND $kind NOT IN ('array', 'object') THEN u.result END, " +
                    "CASE WHEN $kind IN ('array', 'object') THEN cy_value_key(u.result) END, $d, ",
            ),
            sql,
        )
        // Given as its group's first row's JSON, whatever its kind: Oracle refuses a COALESCE of a column's or JSON_SCALAR's JSON
        // beside an aggregate's (ORA-00932, JSON incompatible with JSON).
        assertTrue("SELECT MIN(u.result) KEEP (DENSE_RANK FIRST ORDER BY u.part, u.n) AS result, MIN(u.part * 1000000000.0 + u.n) AS k" in sql, sql)
    }

    @Test
    fun noValueGivenPutsAnAggregatesJsonBesideAColumnsOrJsonScalars() {
        listOf(
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
            "RETURN COUNT { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k }",
            "CALL { MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k } RETURN k",
            "RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k",
            "RETURN [1.0e-200] AS k UNION RETURN [0] AS k",
            "UNWIND [{a: null}] AS x RETURN x.a AS v UNION RETURN null AS v",
        ).forEach { cypher ->
            val sql = compiler.compile(cypher, emptyMap()).sql
            // A COALESCE or CASE that gives JSON reads no aggregate of JSON: MIN or MAX of the row's value, kept or not.
            Regex("""COALESCE\(.*""").findAll(sql).forEach { m ->
                assertFalse(Regex("""M(IN|AX)\(u\.\w+\)""").containsMatchIn(m.value), "$cypher: $sql")
            }
        }
    }

    @Test
    fun aUnionInACallOrACountKeysAListByItsValueKey() {
        val counted = compiler.compile("RETURN COUNT { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }", emptyMap()).sql
        // No order is seen: the group's least.
        assertTrue("SELECT MIN(u.result) AS result FROM (" in counted && "GROUP BY cy_value_key(u.result)" in counted && !union.containsMatchIn(counted), counted)
        val called = compiler.compile("CALL { RETURN [1.0e-200] AS k UNION RETURN [0] AS k } RETURN k", emptyMap()).sql
        val column = Regex("""MIN\(u\.(\w+)\) KEEP \(DENSE_RANK FIRST ORDER BY u\.part, u\.n\) AS (\w+), MIN\(u\.part \* 1000000000\.0 \+ u\.n\) AS first_row""").find(called)
        assertTrue(column != null && column.groupValues[1] == column.groupValues[2], called)
        assertTrue("GROUP BY cy_value_key(u.${column!!.groupValues[1]})" in called && !union.containsMatchIn(called), called)
        // A scalar in COUNT { … }: worked out of its keys, the least NUMBER of its group, as a group's item is.
        val scalar = compiler.compile("RETURN COUNT { RETURN 9007199254740992 AS k UNION RETURN 9007199254740992.0 AS k }", emptyMap()).sql
        assertTrue("THEN CASE WHEN MIN(${big("u.result")}) IS NOT NULL THEN JSON_SCALAR(MIN(${big("u.result")}))" in scalar, scalar)
        // EXISTS { … } and UNION ALL compare no rows, and declare no function.
        for (cypher in listOf("RETURN EXISTS { RETURN [1.0e-200] AS k UNION RETURN [0] AS k }", "RETURN COUNT { RETURN [1.0e-200] AS k UNION ALL RETURN [0] AS k }")) {
            val plain = compiler.compile(cypher, emptyMap()).sql
            assertTrue("cy_value_key" !in plain && "GROUP BY" !in plain, "$cypher: $plain")
        }
    }

    @Test
    fun collectDistinctKeepsAListByItsValueKeyAndANumberByItsValueAlone() {
        val lists = compiler.compile("UNWIND [[1.0e-200], [0], [1], [1.0]] AS l RETURN collect(DISTINCT l)", emptyMap()).sql
        assertTrue("ROW_NUMBER() OVER (PARTITION BY cy_value_key(e.item) ORDER BY e.item_no)" in lists && lists.startsWith("WITH\n$declared"), lists)
        val d = double("e.item")
        // Floats the statement writes: no list or map among them, and no value key.
        val floats = compiler.compile("UNWIND [9007199254740992.0, 1.0e-200, 9007199254740992.0] AS x RETURN collect(DISTINCT x)", emptyMap()).sql
        assertTrue("PARTITION BY CASE WHEN $d IS NULL THEN e.item END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND " in floats && "cy_value_key" !in floats, floats)
        // An integer beside a float, or a property, is of a kind left open: a number by its value, a list or a map by its value key.
        val open = "PARTITION BY CASE WHEN $d IS NULL AND ${kind("e.item")} NOT IN ('array', 'object') THEN e.item END, CASE WHEN ${kind("e.item")} IN ('array', 'object') THEN cy_value_key(e.item) END, $d, CASE WHEN ABS($d) >= 9007199254740992 AND "
        for (cypher in listOf("UNWIND [9007199254740992, 9007199254740992.0, 9007199254740993] AS x RETURN collect(DISTINCT x)", "MATCH (n:K) RETURN collect(DISTINCT n.k)")) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            assertTrue(open in sql, "$cypher: $sql")
        }
        // Texts, as before.
        val texts = compiler.compile("UNWIND ['a', 'b'] AS x RETURN collect(DISTINCT x)", emptyMap()).sql
        assertTrue("PARTITION BY e.item ORDER BY e.item_no" in texts && "cy_value_key" !in texts, texts)
    }

    @Test
    fun aStatementThatWritesDeclaresNoFunctionAndKeepsAListByItsJson() {
        // Its block's queries call no function the query declares: a list by its JSON, as before; a number still by its keys.
        val sql = compiler.compile("UNWIND [[1.0e-200], [0]] AS l CREATE (n:K) WITH collect(DISTINCT l) AS c RETURN size(c)", emptyMap()).sql
        assertTrue("cy_value_key" !in sql && "PARTITION BY e.item ORDER BY e.item_no" in sql, sql)
    }

    @Test
    fun postgresAndSqliteCompareAsBefore() {
        for (cypher in listOf("RETURN [1.0e-200] AS k UNION RETURN [0] AS k", "UNWIND [[1.0e-200], [0]] AS l RETURN collect(DISTINCT l)", "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k")) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertTrue("cy_value_key" !in sql && "KEEP (DENSE_RANK" !in sql, "$cypher: $sql")
            }
        }
        // Postgres's jsonb compares a list by its numbers' values: by the result.
        assertEquals("GROUP BY u.result", groupBy(PostgresCypherCompiler("g").compile("RETURN [1.0e-200] AS k UNION RETURN [0] AS k", emptyMap()).sql))
    }

    @Test
    fun theValueKeyWritesANumberByItsValue() {
        val function = OracleCypherCompiler.VALUE_KEY_FUNCTION
        assertTrue(function.startsWith(declared) && function.endsWith("END;"), function)
        // A whole double in a long's range as the digits of the NUMBER it is, worked out exactly; any other by its bytes.
        assertTrue("ELSIF f = FLOOR(f) AND f >= -9223372036854775808 AND f < 9223372036854775808 THEN add(CAST(FLOOR(f / 4294967296) AS NUMBER)" in function, function)
        assertTrue("add('d' || RAWTOHEX(UTL_RAW.CAST_FROM_BINARY_DOUBLE(f)))" in function && "IF n = TRUNC(n) THEN add(n); ELSE num(TO_BINARY_DOUBLE(n)); END IF;" in function, function)
        // Read as extended JSON, never through a NUMBER, and a key past 3,900 bytes hashed.
        assertTrue("DBMS_UTILITY.GET_HASH_VALUE" in function, function)
        // Parsed as a list's one item, so a scalar or JSON's null, which JSON_ELEMENT_T.parse refuses (ORA-40587), is keyed too:
        // a UNION's column may be a map in one query and a number in another. SQL's null is null; an empty map's keys none.
        assertTrue("k(JSON_ARRAY_T.parse('[' || ext(cy_x) || ']').get(0));" in function && "JSON_ELEMENT_T.parse" !in function, function)
        assertTrue("IF cy_x IS NULL THEN RETURN NULL; END IF;" in function && "IF v.is_Null THEN add('null');" in function, function)
        assertTrue("c := CASE WHEN ks IS NULL THEN 0 ELSE ks.COUNT END;" in function, function)
    }

    @Test
    fun aUnionOfAMapBesideANumberKeysEachByItsValueKey() {
        // queries.yaml, "A null in a map and a missing key are one null": the column is a map in one query, a number in the other.
        val sql = compiler.compile("RETURN {a: 1} AS v UNION RETURN 10 AS v", emptyMap()).sql
        assertEquals("GROUP BY cy_value_key(u.result)", groupBy(sql), sql)
    }
}
