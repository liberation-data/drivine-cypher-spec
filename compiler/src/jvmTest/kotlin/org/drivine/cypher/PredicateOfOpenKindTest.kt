package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * A value whose kind the statement leaves open, read as a predicate (a WHERE, NOT, XOR, a CASE's WHEN, a list's filter or a
 * quantifier's) where it turns out no truth value, is null, and never fails the statement. Neo4j fails it, but only for a row its
 * other conditions leave; a SQL engine orders conditions as it likes, so a test as the statement runs failed statements for rows
 * they exclude (drivine-cypher-spec#453). writes.yaml pins those statements on each store; this runs the predicates on SQLite in
 * memory, and checks that no store's SQL of one can fail by name.
 */
class PredicateOfOpenKindTest {

    /** What [cypher] gives on SQLite in memory: its rows' first values as JSON text, or `fails` and the message. */
    private fun sqlite(cypher: String): String = SqliteHost.connection().use { c ->
        runCatching {
            c.createStatement().use { s ->
                s.executeQuery(SqliteCypherCompiler("g").compile(cypher).sql).use { r -> generateSequence { if (r.next()) r.getString(1) ?: "null" else null }.toList().toString() }
            }
        }.getOrElse { e -> "fails: ${e.message}" }
    }

    @Test
    fun `a predicate of open kind that turns out no truth value is null`() {
        for ((cypher, expected) in listOf(
            "UNWIND [true, 1] AS x WITH x WHERE x RETURN x" to "[true]",
            "UNWIND [true, false, null, 'a'] AS x WITH x WHERE x RETURN x" to "[true]",
            "UNWIND [true, 'a'] AS x RETURN NOT x" to "[false, null]",
            "UNWIND [true, 'b'] AS x RETURN x XOR true" to "[false, null]",
            "UNWIND [true, 1.5] AS x RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[1, 0]",
            "WITH [true, 1] AS l RETURN [x IN l WHERE x]" to "[[true]]",
            "WITH [1, true] AS l RETURN any(x IN l WHERE x)" to "[true]",
            "WITH [1, false] AS l RETURN all(x IN l WHERE x)" to "[false]",
            "WITH [1, true] AS l UNWIND [0] AS i WITH i, l WHERE any(x IN l WHERE x) RETURN i" to "[0]",
            "UNWIND [true, date('2024-01-01')] AS x RETURN NOT x" to "[false, null]",
            "UNWIND [true, false, null, [1]] AS x WITH x WHERE x IS NULL OR x RETURN x" to "[true, null]",
            "UNWIND [true, false, null, [1]] AS x RETURN NOT x" to "[false, true, null, null]",
            "UNWIND [true, {a: 1}] AS x RETURN NOT x" to "[false, null]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN CASE WHEN x THEN 1 ELSE 0 END" to "[0]",
            "UNWIND [null, 1] AS x WITH x LIMIT 1 RETURN [y IN [x] WHERE y]" to "[[]]",
            "UNWIND [1, 'a', {a: 1}, true] AS x RETURN x AND true" to "[null, null, null, true]",
            "UNWIND [1, 'a', {a: 1}, false] AS x RETURN x OR false" to "[null, null, null, false]",
        )) assertEquals(expected, sqlite(cypher), cypher)
    }

    @Test
    fun `a predicate does not fail for a row another condition excludes, in either order`() {
        val rows = "UNWIND [{k: 'flag', v: true}, {k: 'flag', v: false}, {k: 'num', v: 5}, {k: 'text', v: 'x'}] AS m WITH m WHERE "
        for (guard in listOf("m.k = 'flag'", "m.k IN ['flag']", "m.k STARTS WITH 'fl'")) {
            for (condition in listOf("$guard AND NOT m.v", "NOT m.v AND $guard")) assertEquals("[false]", sqlite("${rows}$condition RETURN m.v"), condition)
        }
        for (condition in listOf("m.k <> 'flag' OR NOT m.v", "NOT m.v OR m.k <> 'flag'")) assertEquals("[false, 5, \"x\"]", sqlite("${rows}$condition RETURN m.v"), condition)
    }

    @Test
    fun `no store's SQL of a predicate of open kind fails by name`() {
        // A failure as the statement runs carries its message (textFailure).
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            for (cypher in listOf(
                "MATCH (n) WHERE n.v RETURN n.i",
                "MATCH (n) WHERE NOT n.v RETURN n.i",
                "MATCH (n) RETURN n.v XOR true",
                "MATCH (n) RETURN CASE WHEN n.v THEN 1 END, [x IN n.l WHERE x], any(x IN n.l WHERE x), all(x IN n.l WHERE x)",
                "MATCH (n) WHERE n.a = 1 AND n.b > 2 OR NOT n.c STARTS WITH 'x' RETURN n",
                "MATCH (n) WHERE n.a AND n.b OR n.c RETURN n",
            )) {
                val sql = compiler.compile(cypher).sql
                assertFalse("as in Neo4j" in sql, "${compiler::class.simpleName}, $cypher: $sql")
            }
        }
    }
}
