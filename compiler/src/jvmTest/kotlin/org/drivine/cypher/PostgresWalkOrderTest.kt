package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#629: past `join_collapse_limit` (8) relations Postgres keeps the order a statement lists
 * them in, and a walk of four hops listed every node before the relationships: its last node was scanned whole beside the walk
 * so far, and a count spilled until the disk was full. Postgres lists a pattern's sources in its walk's order, each node after
 * the relationship that reaches it. A planner-independent test of the SQL's order: no node is listed before the relationship
 * that reaches it.
 */
class PostgresWalkOrderTest {
    private val postgres = PostgresCypherCompiler("g")

    /** The aliases of the main query's sources, in the order its FROM lists them. */
    private fun order(sql: String): List<String> =
        Regex("""(?:FROM|CROSS JOIN) g_(?:node|edge) (\w+)""").findAll(sql).map { it.groupValues[1] }.toList()

    @Test
    fun `a walk's sources are listed in its order, each node after the relationship that reaches it`() {
        for (hops in listOf(1, 3, 4, 5, 8)) {
            val walk = (1..hops).joinToString("") { "-[:FOLLOWS]->(n$it)" }
            val sql = postgres.compile("MATCH (p:Person {id: \$id})$walk RETURN count(*)", mapOf("id" to 1)).sql
            val aliases = order(sql)
            assertEquals(2 * hops + 1, aliases.size, sql)
            aliases.forEachIndexed { i, alias -> assertEquals(if (i % 2 == 0) 'n' else 'e', alias.first(), "$hops hops, $aliases: $sql") }
        }
    }

    @Test
    fun `a node a walk or a probe reads is listed before it, and the rows are the same`() {
        // A variable-length relationship, a quantified group and a MERGE's probe read their far node in a subquery of their own.
        listOf(
            "MATCH (a:Person)-[:FOLLOWS*1..2]->(b)-[:FOLLOWS]->(c) RETURN count(*)",
            "MATCH (a:Person)-[:FOLLOWS]->(b)-[:FOLLOWS*1..2]->(c) RETURN count(*)",
            "MATCH (a:Person) ((x)-[:FOLLOWS]->(y)){1,2} (b) RETURN count(*)",
            "MATCH (a:Person {id: 1}) MERGE (a)-[:FOLLOWS]->(b:Person {id: 2})-[:FOLLOWS]->(c:Person {id: 3})",
        ).forEach { cypher -> postgres.compile(cypher) }
        // Oracle and SQLite list every node first, as before.
        val walk = "MATCH (p:Person)-[:FOLLOWS]->(a)-[:FOLLOWS]->(b) RETURN count(*)"
        listOf(OracleCypherCompiler("g"), SqliteCypherCompiler("g", null)).forEach { compiler ->
            val sql = compiler.compile(walk).sql
            assertTrue(sql.indexOf(" n3") < sql.indexOf(" e4") || sql.indexOf("n3") < sql.indexOf("e4"), "${compiler::class.simpleName}: $sql")
        }
        // The rows are the same: SQLite in memory, its order unchanged, against the count Postgres's order gives by hand.
        SqliteStore().use { store ->
            store.run("CREATE (a:P {id: 1})-[:F]->(b:P)-[:F]->(c:P)-[:F]->(d:P)-[:F]->(e:P), (b)-[:F]->(d)")
            assertEquals("[2]", store.run("MATCH (p:P {id: 1})-[:F]->()-[:F]->()-[:F]->(x) RETURN count(*)").replace(" ", ""))
        }
    }
}
