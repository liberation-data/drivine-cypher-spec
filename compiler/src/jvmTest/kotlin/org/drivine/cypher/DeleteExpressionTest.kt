package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A `DELETE` of an expression, not only of a variable: a list's item, a map's value, nested or not, a path, a property. What
 * Neo4j deletes is deleted, by its id; a value that is no node, relationship or path is refused as the statement compiles
 * where its kind is known, and fails it as it runs where only the row tells, as Neo4j fails it (openCypher's TCK, Delete1 [8],
 * Delete2 [5], Delete3 [1] and [2], Delete5 [1] to [6] and [9]). Run on SQLite in memory, through the procedure a write
 * compiles to; what each store gives is the spec's, in `writes.yaml` ("DELETE of an expression", "DELETE of a path") and
 * `refusals.yaml` ("DELETE of what is no node, relationship or path").
 */
class DeleteExpressionTest {
    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    /** The nodes and relationships the store holds, as `[nodes, relationships]`. */
    private fun SqliteStore.counts() = run("OPTIONAL MATCH (n) WITH count(n) AS n OPTIONAL MATCH ()-[r]->() WITH n, count(r) AS r RETURN [n, r]")

    /** What [cypher] gives over the graph [setup] makes, with [parameters], and the nodes and relationships it leaves. */
    private fun deleting(setup: List<String>, cypher: String, parameters: Map<String, Any?> = emptyMap()): Pair<String, String> = SqliteStore().use { store ->
        setup.forEach { assertEquals("[]", store.run(it), it) }
        store.run(cypher, parameters) to store.counts()
    }

    private val friends = listOf("CREATE (u:User) CREATE (u)-[:FRIEND]->() CREATE (u)-[:FRIEND]->() CREATE (u)-[:FRIEND]->() CREATE (u)-[:FRIEND]->()")
    private val pair = listOf("CREATE (a:User), (b:User) CREATE (a)-[:R]->(b) CREATE (b)-[:R]->(a)")

    /** The TCK's scenarios that delete: their setup, their statement, their parameters, and the nodes and relationships they leave. */
    private val scenarios = listOf(
        // Delete5 [1]: a node of a list, with its relationship.
        Triple(friends, "MATCH (:User)-[:FRIEND]->(n) WITH collect(n) AS friends DETACH DELETE friends[\$friendIndex]", mapOf("friendIndex" to 1L)) to "[[4,3]]",
        // Delete5 [2]: a relationship of a list.
        Triple(friends, "MATCH (:User)-[r:FRIEND]->() WITH collect(r) AS friendships DETACH DELETE friendships[\$friendIndex]", mapOf("friendIndex" to 1L)) to "[[5,3]]",
        // Delete5 [3]: nodes of a map.
        Triple(listOf("CREATE (:User), (:User)"), "MATCH (u:User) WITH {key: u} AS nodes DELETE nodes.key", emptyMap<String, Any?>()) to "[[0,0]]",
        // Delete5 [4]: relationships of a map.
        Triple(pair, "MATCH (:User)-[r]->(:User) WITH {key: r} AS rels DELETE rels.key", emptyMap<String, Any?>()) to "[[2,0]]",
        // Delete5 [5]: a node of a list in a map, with its relationships.
        Triple(pair, "MATCH (u:User) WITH {key: collect(u)} AS nodeMap DETACH DELETE nodeMap.key[0]", emptyMap<String, Any?>()) to "[[1,0]]",
        // Delete5 [6]: a relationship of a list in a map in a map.
        Triple(pair, "MATCH (:User)-[r]->(:User) WITH {key: {key: collect(r)}} AS rels DELETE rels.key.key[0]", emptyMap<String, Any?>()) to "[[2,1]]",
        // Delete3 [1]: a path, with its nodes' relationships.
        Triple(
            listOf("CREATE (x:X), (n1), (n2), (n3) CREATE (x)-[:R]->(n1) CREATE (n1)-[:R]->(n2) CREATE (n2)-[:R]->(n3)"),
            "MATCH p = (:X)-->()-->()-->() DETACH DELETE p", emptyMap<String, Any?>(),
        ) to "[[0,0]]",
        // Delete3 [2]: a null path.
        Triple(emptyList<String>(), "OPTIONAL MATCH p = ()-->() DETACH DELETE p", emptyMap<String, Any?>()) to "[[0,0]]",
    )

    @Test
    fun `the TCK's DELETE of a list's item, a map's value or a path deletes what Neo4j deletes`() {
        for ((scenario, left) in scenarios) {
            val (setup, cypher, parameters) = scenario
            assertEquals("[] leaving $left", deleting(setup, cypher, parameters).let { (given, counts) -> "$given leaving $counts" }, cypher)
        }
    }

    @Test
    fun `each store compiles the TCK's DELETE of an expression`() {
        for ((scenario, _) in scenarios) for (compiler in compilers) {
            val (_, cypher, parameters) = scenario
            assertTrue(compiler.compile(cypher, parameters).sql.isNotEmpty(), "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a DELETE of a label, a type or a value of a kind the statement knows is refused as it compiles, as Neo4j refuses it`() {
        for ((cypher, message) in listOf(
            // Delete1 [8], Delete2 [5] and Delete5 [9].
            "MATCH (n) DELETE n:Person" to "DELETE removes a node or a relationship, not a label or a type: use REMOVE n:Person, as in Neo4j.",
            "MATCH ()-[r:T]-() DELETE r:T" to "DELETE removes a node or a relationship, not a label or a type, as in Neo4j: DELETE r removes r with its type.",
            "MATCH () DELETE 1 + 1" to "DELETE takes a node, a relationship or a path, not an integer, as in Neo4j.",
            "MATCH (n) DELETE n, 'a'" to "DELETE takes a node, a relationship or a path, not a text, as in Neo4j.",
            "MATCH (n) DELETE {a: n}" to "DELETE takes a node, a relationship or a path, not a map, as in Neo4j.",
            "MATCH (n) DELETE [n]" to "DELETE takes a node, a relationship or a path, not a list, as in Neo4j.",
            "MATCH (n) WITH collect(n) AS ns DETACH DELETE ns" to "DELETE takes a node, a relationship or a path, not a list, as in Neo4j.",
            "MATCH (n) DELETE n.x > 1" to "DELETE takes a node, a relationship or a path, not a truth value, as in Neo4j.",
            "MATCH (n) DELETE toString(n.x)" to "DELETE takes a node, a relationship or a path, not a text, as in Neo4j.",
            "MATCH (n) DELETE date('2024-01-01')" to "DELETE takes a node, a relationship or a path, not a temporal value, as in Neo4j.",
        )) for (compiler in compilers) {
            val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }
            assertEquals(message, refused.message, "${compiler::class.simpleName}: $cypher")
        }
        // A parameter given a value of another kind, as Neo4j types it when it plans the statement.
        for (compiler in compilers) {
            val refused = assertThrows<CompilerException> { compiler.compile("MATCH (n) DELETE \$p", mapOf("p" to 1.5)) }
            assertEquals("DELETE takes a node, a relationship or a path, not a float, as in Neo4j.", refused.message)
        }
    }

    @Test
    fun `none of the refusals as it compiles reads as not compiled yet`() {
        // The TCK's runner passes an error it expects only where it isn't a refusal of what isn't compiled yet.
        for (cypher in listOf("MATCH (n) DELETE n:Person", "MATCH ()-[r:T]-() DELETE r:T", "MATCH () DELETE 1 + 1")) for (compiler in compilers) {
            val refused = assertThrows<CompilerException> { compiler.compile(cypher) }
            assertFalse(refused.message!!.contains("is not compiled to SQL yet"), "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a node a list or a map holds that still has a relationship fails a plain DELETE, which then deletes nothing`() {
        val related = listOf("CREATE (:User)-[:R]->(:V)")
        for (cypher in listOf(
            "MATCH (u:User) WITH {key: u} AS m DELETE m.key",
            "MATCH (u:User) WITH collect(u) AS l DELETE l[0]",
            "MATCH (u:User) WITH [u] AS l DELETE l[0]",
        )) {
            val (given, left) = deleting(related, cypher)
            assertContains(given, "A node is deleted that still has relationships", message = cypher)
            assertEquals("[[2,1]]", left, cypher)
        }
        assertEquals("[] leaving [[1,0]]", deleting(related, "MATCH (u:User) WITH [u] AS l DETACH DELETE l[0]").let { (g, l) -> "$g leaving $l" })
    }

    @Test
    fun `a value whose kind only the row tells that is no node, relationship or path fails the statement, which then writes nothing`() {
        val one = listOf("CREATE (:User {x: 1, l: [1, 2]})")
        for (cypher in listOf(
            "MATCH (u:User) DELETE u.x",
            "MATCH (u:User) DELETE u.l[0]",
            "MATCH (u:User) DELETE u['x']",
            "MATCH (u:User) SET u.y = 2 DELETE u.y",
            "MATCH (u:User) WITH u, [u, 1] AS l DETACH DELETE l[1]",
            "MATCH (u:User) WITH u, {a: u, b: 'b'} AS m DELETE m.b",
        )) {
            val (given, left) = deleting(one, cypher)
            assertContains(given, "DELETE takes a node, a relationship or a path, and a row gives it a value that is none of them, as in Neo4j.", message = cypher)
            assertEquals("[[1,0]]", left, cypher)
        }
        // A parameter's key, which Neo4j fails only as a row reads it.
        val (given, _) = deleting(one, "MATCH (u:User) DELETE \$m.k", mapOf("m" to mapOf("k" to 1L)))
        assertContains(given, "a row gives it a value that is none of them")
    }

    @Test
    fun `a null deletes nothing`() {
        val one = listOf("CREATE (:User)")
        for (cypher in listOf(
            "MATCH (u:User) DELETE u.missing RETURN 1",
            "MATCH (u:User) DELETE null RETURN 1",
            "MATCH (u:User) DELETE \$p RETURN 1",
            "MATCH (u:User) WITH [u, null] AS l DELETE l[1] RETURN 1",
            "MATCH (u:User) WITH [u] AS l DELETE l[5] RETURN 1",
            "MATCH (u:User) OPTIONAL MATCH (u)-->(v) WITH {k: v} AS m DETACH DELETE m.k RETURN 1",
            "MATCH (u:User) OPTIONAL MATCH (u)-[r]->() WITH [r] AS l DELETE l[0] RETURN 1",
        )) assertEquals("[1] leaving [[1,0]]", deleting(one, cypher, mapOf("p" to null)).let { (g, l) -> "$g leaving $l" }, cypher)
    }

    @Test
    fun `a node and a relationship deleted together, or a node named twice, are each deleted once`() {
        val related = listOf("CREATE (:User)-[:R]->(:V)")
        for (cypher in listOf(
            "MATCH (u:User)-[r]->(v) WITH u, v, {key: r} AS m DELETE m.key, u, v",
            "MATCH (u:User)-[r]->(v) WITH [u, v, r] AS l DELETE l[2], l[0], l[1]",
            "MATCH (u:User)-[r]->(v) WITH u, v, [u, u] AS l DETACH DELETE l[0], l[1], u, v",
        )) assertEquals("[] leaving [[0,0]]", deleting(related, cypher).let { (g, l) -> "$g leaving $l" }, cypher)
    }

    @Test
    fun `a plain DELETE of a path deletes its relationships and nodes, and fails where a node has another`() {
        val chain = listOf("CREATE (:X)-[:R]->(:N1)-[:R]->(:N2)")
        assertEquals("[] leaving [[0,0]]", deleting(chain, "MATCH p = (:X)-->()-->() DELETE p").let { (g, l) -> "$g leaving $l" })
        val (given, left) = deleting(chain, "MATCH p = (:X)-->() DELETE p")
        assertContains(given, "A node is deleted that still has relationships")
        assertEquals("[[3,2]]", left)
        assertEquals("[] leaving [[1,0]]", deleting(chain, "MATCH p = (:X)-->() DETACH DELETE p").let { (g, l) -> "$g leaving $l" })
        assertEquals("[] leaving [[3,2]]", deleting(chain, "OPTIONAL MATCH p = (:X)-[:NONE]->() DELETE p").let { (g, l) -> "$g leaving $l" })
        // A path of one node, and one carried past a write.
        assertEquals("[] leaving [[2,1]]", deleting(chain, "MATCH p = (:X) DETACH DELETE p").let { (g, l) -> "$g leaving $l" })
        assertEquals("[] leaving [[0,0]]", deleting(chain, "MATCH p = (x:X)-->()-->() SET x.k = 1 WITH p DELETE p").let { (g, l) -> "$g leaving $l" })
    }

    @Test
    fun `a node or a relationship a list or a map holds is still deleted past a write that carries it, in a FOREACH and in a CALL`() {
        val related = listOf("CREATE (:User)-[:R]->(:V)")
        for (cypher in listOf(
            "MATCH (u:User)-[r]->(v) WITH u, {key: r} AS m SET u.x = 1 WITH m DELETE m.key",
            "MATCH (u:User)-[r]->(v) WITH u, {key: r} AS m CREATE (:W) WITH m DELETE m.key",
            "MATCH (u:User)-[r]->(v) WITH collect(r) AS l FOREACH (x IN [1] | DELETE l[0])",
            "MATCH (u:User)-[r]->(v) WITH {key: r} AS m CALL (m) { DELETE m.key }",
        )) {
            val (given, left) = deleting(related, cypher)
            assertEquals("[]", given, cypher)
            assertTrue(left.endsWith(",0]]"), "$cypher left $left")
        }
    }

    @Test
    fun `a value that may be a node held by its properties alone, or a list of paths, is still refused as not compiled yet`() {
        for ((cypher, message) in listOf(
            "MATCH (n) WITH head(collect(n)) AS h DELETE h" to "A DELETE of a value that may be a node or a relationship without its id is Cypher, and is not compiled to SQL yet.",
            // Delete5 [7]: a list of paths waits for typed paths (liberation-data/drivine-cypher-spec#163).
            "MATCH p = (:User)-[r]->(:User) WITH {key: collect(p)} AS pathColls DELETE pathColls.key[0], pathColls.key[1]" to
                "A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).",
        )) for (compiler in compilers) {
            assertEquals(message, assertThrows<CompilerException> { compiler.compile(cypher) }.message, "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a statement whose DELETEs take variables alone carries no identity in its rows`() {
        for (compiler in compilers) for (cypher in listOf(
            "MATCH (n) WITH n, {k: n} AS m DELETE n RETURN m",
            "MATCH (n) WITH n, [n] AS l SET n.x = 1 WITH n, l DETACH DELETE n RETURN size(l)",
        )) assertFalse(compiler.compile(cypher).sql.contains("v2i"), "${compiler::class.simpleName}: $cypher")
    }

    @Test
    fun `writes yaml's cases of a DELETE of an expression and of a path give the spec's rows on SQLite`() {
        val json = ObjectMapper()
        for (name in listOf("DELETE of an expression", "DELETE of a path")) SqliteStore().use { store ->
            val case = CypherSpec.load("writes.yaml").cases.single { it.name == name }
            case.steps.filter { step -> step.only?.let { "sql" in it || "sqlite" in it } != false && "sqlite" !in step.except && "sql" !in step.except }.forEachIndexed { i, step ->
                val where = "$name, step ${i + 1}: ${step.cypher}"
                val rows = runCatching { store.rows(step.cypher, step.parameters) }
                when {
                    step.error != null -> assertTrue(rows.isFailure, "$where gave ${rows.getOrNull()}")
                    step.rows != null -> assertEquals(json.valueToTree<com.fasterxml.jackson.databind.JsonNode>(step.rows).toString(), rows.getOrElse { fail("$where failed: ${it.message}") }.joinToString(",", "[", "]"), where)
                    else -> rows.getOrElse { fail("$where failed: ${it.message}") }
                }
            }
        }
    }
}
