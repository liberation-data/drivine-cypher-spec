package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#629: past `join_collapse_limit` (8) relations Postgres keeps the order a statement lists
 * them in, and a walk of four hops listed every node before the relationships: its last node was scanned whole beside the walk
 * so far, and a count spilled until the disk was full. Postgres lists a pattern's sources in its walk's order, each node after
 * the relationship that reaches it. A planner-independent test of the SQL's order: no node is listed before the relationship
 * that reaches it.
 */
class PostgresWalkOrderTest {
    private val postgres = PostgresCypherCompiler("g")

    /** The aliases of the main query's sources, in the order its FROM lists them: not a walk's join of its own, `ON` its rows. */
    private fun order(sql: String): List<String> =
        Regex("""(?:FROM|JOIN) g_(?:node|edge) (\w++)(?! ON \w+\.)""").findAll(sql).map { it.groupValues[1] }.toList()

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
    fun `a node a walk or a probe reads is listed before it`() {
        // A variable-length relationship, a quantified group and a MERGE's probe read their far node in a subquery of their own,
        // so it is listed before them; a node past them, reached by a plain relationship, is listed after that one. Each source,
        // its kind: `n` a node, `e` a relationship, as the FROM lists the tables (a MERGE's, of the loop that reads it, first).
        mapOf(
            "MATCH (a:Person)-[:FOLLOWS*1..2]->(b)-[:FOLLOWS]->(c)-[:FOLLOWS]->(d) RETURN count(*)" to "nnenen",
            "MATCH (a:Person)-[:FOLLOWS]->(b)-[:FOLLOWS*1..2]->(c {id: 1}) RETURN count(*)" to "nnen",
            "MATCH (a:Person) ((x)-[:FOLLOWS]->(y)){1,2} (b)-[:FOLLOWS]->(c) RETURN count(*)" to "nnen",
            "MATCH (a:Person {id: 1}) MERGE (a)-[:FOLLOWS]->(b:Person {id: 2})-[:FOLLOWS]->(c:Person {id: 3})" to "nnnnee",
        ).forEach { (cypher, kinds) ->
            val sql = postgres.compile(cypher).sql
            assertEquals(kinds, order(sql).take(kinds.length).joinToString("") { it.take(1) }, sql)
        }
    }

    @Test
    fun `a walk from a node bound before it starts with the relationship, and a walk a write reads keeps its order`() {
        // `p`, read by the subquery `w…` of the WITH: the walk's sources past it start with the relationship that leaves it.
        val bound = postgres.compile("MATCH (p:Person {id: 1}) WITH p MATCH (p)-[:FOLLOWS]->(a)-[:FOLLOWS]->(b) RETURN count(*)").sql
        assertEquals("enen", order(bound.substringAfter(") w")).joinToString("") { it.take(1) }, bound)
        // A statement that writes reads its rows by a query of their own, inside the function it runs.
        val written = postgres.compile("MATCH (p:Person {id: 1})-[:FOLLOWS]->(a)-[:FOLLOWS]->(b)-[:FOLLOWS]->(c) SET c.seen = true").sql
        assertEquals("nenenen", order(written).joinToString("") { it.take(1) }, written)
    }

    @Test
    fun `Oracle and SQLite list every node first, as before`() {
        val walk = "MATCH (p:Person)-[:FOLLOWS]->(a)-[:FOLLOWS]->(b) RETURN count(*)"
        listOf(OracleCypherCompiler("g"), SqliteCypherCompiler("g", null)).forEach { compiler ->
            val sql = compiler.compile(walk).sql
            assertEquals("nnnee", order(sql).joinToString("") { it.take(1) }, "${compiler::class.simpleName}: $sql")
        }
    }
}
