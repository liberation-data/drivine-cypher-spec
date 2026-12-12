package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * drivine-cypher-spec#472: a list added to null, or null to a list, is null, as Neo4j gives it, where the SQL stores gave the
 * list with the null as an item (queries.yaml's "A list and a null added"). This runs the issue's reads on SQLite in memory,
 * whose `drivine_add` still takes a null into a list, and checks the SQL Postgres and Oracle are given.
 */
class ListPlusNullTest {

    /** What [cypher] gives on SQLite in memory: each row's first value as JSON text. */
    private fun sqlite(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<String> = SqliteHost.connection().use { c ->
        val compiled = SqliteCypherCompiler("g").compile(cypher, parameters)
        // SQLite numbers each name it binds by where it first comes: these statements bind one at most.
        c.prepareStatement(compiled.sql).use { s ->
            compiled.parameters.values.forEachIndexed { i, v -> s.setObject(i + 1, v) }
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1) ?: "null") } }
        }
    }

    private val nulls = listOf(
        "RETURN [1] + null", "RETURN null + [1]", "RETURN [] + null", "RETURN [[1]] + null", "RETURN size([1] + null)",
        "RETURN [1] + CASE WHEN false THEN 2 END", "RETURN [1] + coalesce(null, null)", "RETURN [1] + head([])",
        "WITH {k: null} AS m RETURN [1] + m.k", "RETURN reduce(acc = [], x IN [1, null] | acc + x)",
    )

    @Test
    fun `a list and a null are null on SQLite`() {
        nulls.forEach { assertEquals(listOf("null"), sqlite(it), it) }
        assertEquals(listOf("null"), sqlite("WITH [1] AS l RETURN l + \$x", mapOf("x" to null)))
        assertEquals(listOf("null"), sqlite("WITH [1] AS l RETURN \$x + l", mapOf("x" to null)))
        assertEquals(listOf("null"), sqlite("RETURN \$l + null", mapOf("l" to listOf(1))))
        assertEquals(listOf("[0,1]", "null"), sqlite("UNWIND [1, null] AS x RETURN [0] + x"))
    }

    @Test
    fun `a list and a list that holds null are put together as before on SQLite`() {
        assertEquals(listOf("[1,null]"), sqlite("RETURN [1] + [null]"))
        assertEquals(listOf("[null,1]"), sqlite("RETURN [null] + [1]"))
        assertEquals(listOf("[1,2]"), sqlite("RETURN [1] + 2"))
        assertEquals(listOf("[2,1]"), sqlite("RETURN 2 + [1]"))
    }

    @Test
    fun `a text that reads as JSON's null or a list is an item beside a list on SQLite`() {
        assertEquals(listOf("[1,\"null\"]"), sqlite("RETURN [1] + 'null'"))
        assertEquals(listOf("[\"null\",1]"), sqlite("RETURN 'null' + [1]"))
        assertEquals(listOf("[1,\"null\"]"), sqlite("WITH [1] AS l RETURN l + \$s", mapOf("s" to "null")))
        assertEquals(listOf("[\"null\",1]"), sqlite("WITH [1] AS l RETURN \$s + l", mapOf("s" to "null")))
        assertEquals(listOf("[1,\"[2]\"]"), sqlite("WITH [1] AS l RETURN l + \$s", mapOf("s" to "[2]")))
        assertEquals(listOf("[1,\"abc\"]"), sqlite("WITH [1] AS l RETURN l + \$s", mapOf("s" to "abc")))
    }

    @Test
    fun `Postgres and Oracle add an item to a list only where it is no null`() {
        mapOf(
            PostgresCypherCompiler("g") to listOf("jsonb_typeof(", ") <> 'null' THEN "),
            OracleCypherCompiler("g") to listOf("type()') <> 'null' THEN JSON_TRANSFORM("),
        ).forEach { (compiler, guards) ->
            (nulls + "MATCH (n) RETURN n.l + n.nope").forEach { cypher ->
                val sql = compiler.compile(cypher).sql
                guards.forEach { assertContains(sql, it, message = "${compiler::class.simpleName}: $cypher") }
            }
        }
    }
}
