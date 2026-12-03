package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#485: `SET n = x` and `SET n += x` of an `x` that is no map, node or relationship took the
 * place of all the node's properties on the SQL stores, where Neo4j refuses the statement. Refused here where the statement or a
 * parameter's value says so, as Neo4j refuses it when it plans; a value only the row tells is failed as the row is written. What
 * each store gives is the spec's, in `refusals.yaml` and `writes.yaml`.
 */
class SetPropertiesFromNoMapTest {

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    private fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compilers.forEach { compiler ->
        val message = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message!!
        assertTrue(message.startsWith("All the properties of a node or a relationship are set from a map"), "${compiler::class.simpleName}, $cypher: $message")
    }

    private fun compiled(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compilers.forEach { compiler ->
        runCatching { compiler.compile(cypher, parameters) }.onFailure { throw AssertionError("${compiler::class.simpleName}, $cypher", it) }
    }

    @Test
    fun `a value the statement or a parameter makes no map is refused`() {
        listOf(
            "MATCH (n) SET n = 'text'" to emptyMap(),
            "MATCH (n) SET n += 'text'" to emptyMap(),
            "MATCH (n) SET n += n.k" to emptyMap(),
            "MATCH (n) SET n = n.t" to emptyMap(),
            "MATCH ()-[r]->() SET r = 'text'" to emptyMap(),
            "MATCH (n) SET n += date('2024-02-29')" to emptyMap(),
            "MATCH (n) WITH n, date('2024-02-29') AS t SET n += t" to emptyMap(),
            "CREATE (n:T) SET n = date('2024-02-29')" to emptyMap(),
            "MATCH (n) SET n = [1]" to emptyMap(),
            "MATCH (n) SET n = toUpper('a')" to emptyMap(),
            "MATCH (n) SET n = size(n.l)" to emptyMap(),
            "MATCH (n) SET n = n.k + 1" to emptyMap(),
            "MATCH (n) SET n = n.k = 1" to emptyMap(),
            "MATCH (n) SET n = coalesce(null, 'text')" to emptyMap(),
            "MATCH (n) SET n = CASE WHEN n.k = 1 THEN 'a' ELSE 'b' END" to emptyMap(),
            "MATCH (n) WITH n WHERE n.k = 5 SET n = 'text'" to emptyMap(),
            "MATCH (n) WITH n, 1 AS x SET n += x" to emptyMap(),
            "MATCH (n) MERGE (m:T {k: 1}) ON MATCH SET m = 'text'" to emptyMap(),
            "MERGE (m:T {k: 1}) ON CREATE SET m += 'text'" to emptyMap(),
            "MATCH (n) FOREACH (x IN [1] | SET n = 'text')" to emptyMap(),
            // A parameter given as no map.
            "MATCH (n) SET n = \$p" to mapOf("p" to "text"),
            "MATCH (n) SET n += \$p" to mapOf("p" to 1),
            "MATCH (n) SET n = \$p" to mapOf("p" to 1.5),
            "MATCH (n) SET n = \$p" to mapOf("p" to true),
            "MATCH (n) SET n = \$p" to mapOf("p" to listOf<Any>()),
            "MATCH (n) SET n = \$p" to mapOf("p" to listOf(mapOf("a" to 1))),
            "MATCH (n) WITH n WHERE n.k = 5 SET n = \$p" to mapOf("p" to "text"),
            "CREATE (n:T \$p)" to mapOf("p" to "text"),
            "CREATE (n:T \$p)" to mapOf("p" to listOf(1)),
            "MATCH (n)-[r]->() SET r += \$p" to mapOf("p" to 1),
        ).forEach { (cypher, parameters) -> refused(cypher, parameters) }
    }

    @Test
    fun `a map, a node, a relationship, and a value only the row tells, are compiled`() {
        listOf(
            "MATCH (n) SET n = {a: 1}" to emptyMap(),
            "MATCH (n) SET n += {a: 1}" to emptyMap(),
            "MATCH (n), (m) SET n = m" to emptyMap(),
            "MATCH (n)-[r]->(m) SET m += r" to emptyMap(),
            "MATCH (n) SET n = properties(n)" to emptyMap(),
            "MATCH (n) SET n += n {.k}" to emptyMap(),
            "MATCH (n) SET n = \$p" to mapOf("p" to mapOf("a" to 1)),
            "CREATE (n:T \$p)" to mapOf("p" to mapOf("a" to 1)),
            // Null, and values only the row tells: failed as the row is written.
            "MATCH (n) SET n = null" to emptyMap(),
            "MATCH (n) SET n += \$p" to mapOf("p" to null),
            "MATCH (n) UNWIND \$rows AS row SET n = row" to mapOf("rows" to listOf("text")),
            "MATCH (n) UNWIND \$rows AS row SET n = row.p" to mapOf("rows" to listOf(mapOf("p" to 1))),
            "MATCH (n) UNWIND [{a: 1}, 'text'] AS x SET n = x" to emptyMap(),
            "MATCH (n) SET n = coalesce(n.m, {a: 1})" to emptyMap(),
            "MATCH (n) SET n = head([{a: 1}])" to emptyMap(),
            "MATCH (n) WITH n, \$p AS x SET n = x" to mapOf("p" to "text"),
            // A name bound again as a map.
            "MATCH (n) WITH n, 'text' AS x WITH n, {a: 1} AS x SET n = x" to emptyMap(),
        ).forEach { (cypher, parameters) -> compiled(cypher, parameters) }
    }
}
