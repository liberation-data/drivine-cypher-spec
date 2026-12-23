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
 * Neo4j deletes is deleted, by its id, where the value is built of nodes and relationships alone (`entityShape`); a value
 * that is no node, relationship or path is refused as the statement compiles where its kind is known, as Neo4j refuses it, and
 * any other value as not compiled yet (openCypher's TCK, Delete1 [8], Delete2 [5], Delete3 [1] and [2], Delete5 [1] to [6]
 * and [9]). Run on SQLite in memory, through the procedure a write compiles to; what each store gives is the spec's, in
 * `writes.yaml` ("DELETE of an expression", "DELETE of a path") and `refusals.yaml` ("DELETE of what is no node, relationship
 * or path", "DELETE of a value not built of nodes and relationships alone").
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
            // Neo4j types a property of a node or a relationship as a property value, even where it is missing or set first.
            "MATCH (n) DELETE n.x" to "DELETE takes a node, a relationship or a path, not a property value, as in Neo4j.",
            "MATCH (n) SET n.y = 2 DELETE n.y" to "DELETE takes a node, a relationship or a path, not a property value, as in Neo4j.",
            "MATCH ()-[r]->() DETACH DELETE r.x" to "DELETE takes a node, a relationship or a path, not a property value, as in Neo4j.",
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
        // Where one row's node has no relationship and the next's has one, neither is deleted.
        val (failed, kept) = deleting(listOf("CREATE (:User {k: 1}), (:User {k: 2})-[:R]->(:V)"), "MATCH (u:User) WITH u ORDER BY u.k WITH {k: u} AS m DELETE m.k")
        assertContains(failed, "A node is deleted that still has relationships")
        assertEquals("[[3,1]]", kept)
    }

    /** The message a value not built of nodes and relationships alone is refused with, as not compiled yet. */
    private val notBuilt = "A DELETE of a value not built of nodes and relationships alone is Cypher, and is not compiled to SQL yet."

    /** That each store refuses [cypher], given [parameters], as a DELETE of a value not built of nodes and relationships alone. */
    private fun refused(cypher: String, parameters: Map<String, Any?> = emptyMap()) {
        for (compiler in compilers) {
            assertEquals(notBuilt, assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, parameters) }.message, "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a value that may hold what is no node or relationship is refused as not compiled yet, and writes nothing`() {
        for (cypher in listOf(
            // A property, or an item or a key of one, of a node.
            "MATCH (u:User) DELETE u.l[0]",
            "MATCH (u:User) DELETE u['x']",
            // A list or a map of values of many kinds, which Neo4j fails as it runs where the row gives no node.
            "MATCH (u:User) WITH u, [u, 1] AS l DETACH DELETE l[1]",
            "MATCH (u:User) WITH u, [u, 1] AS l DETACH DELETE l[0]",
            "MATCH (u:User) WITH u, {a: u, b: 'b'} AS m DELETE m.b",
            // A list of one node, which Oracle's lax JSON path read the node's id of, and a list beside a node.
            "MATCH (u:User) WITH u, {key: [u]} AS m DETACH DELETE m.key",
            "MATCH (u:User) WITH u, [u, [u]] AS l DETACH DELETE l[1]",
            // A map whose key is the one a node's or a relationship's identity is held at, which deleted the node of that id.
            "MATCH (u:User) WITH u, [u, {` node`: id(u)}] AS l DETACH DELETE l[1]",
            "MATCH (u:User) WITH u, {a: u, b: {` relationship`: 1}} AS m DETACH DELETE m.b",
            "MATCH (u:User) WITH u, [u, {` node`: u}] AS l DETACH DELETE l[1]",
            "MATCH (u:User) WITH {` node`: u} AS m DETACH DELETE m.` node`",
            "MATCH (u:User) WITH [{` relationship`: u}] AS l DETACH DELETE l[0].` relationship`",
            // A parameter, and a parameter's key.
            "MATCH (u:User) DELETE \$m.k",
            "MATCH (u:User) DELETE \$p",
            // A value whose kind only the row tells carried by a WITH.
            "MATCH (u:User) WITH u, [u, 5] AS l DETACH DELETE l[u.k - 1]",
            "MATCH (u:User) WITH u.l AS l DELETE l[0]",
        )) {
            refused(cypher, mapOf("m" to mapOf("k" to 1L), "p" to null))
            assertEquals("[[1,0]]", deleting(listOf("CREATE (:User {k: 1, x: 1, l: [1, 2]})"), cypher, mapOf("m" to mapOf("k" to 1L), "p" to null)).second, cypher)
        }
    }

    @Test
    fun `a null deletes nothing`() {
        val one = listOf("CREATE (:User)")
        for (cypher in listOf(
            "MATCH (u:User) DELETE null RETURN 1",
            "MATCH (u:User) WITH [u, null] AS l DELETE l[1] RETURN 1",
            "MATCH (u:User) WITH [u] AS l DELETE l[5] RETURN 1",
            "MATCH (u:User) WITH [u] AS l DELETE l[-2] RETURN 1",
            "MATCH (u:User) WITH collect(u) AS l DELETE l[-2], l[1] RETURN 1",
            // A variable a WITH binds to null, beside an expression, so the statement carries shapes.
            "MATCH (u:User) WITH [u] AS l, null AS x DELETE x, l[5] RETURN 1",
            "MATCH (u:User) OPTIONAL MATCH (u)-->(v) WITH {k: v} AS m DETACH DELETE m.k RETURN 1",
            "MATCH (u:User) OPTIONAL MATCH (u)-[r]->() WITH [r] AS l DELETE l[0] RETURN 1",
            // A missing key, an index that is null and a FOREACH's index past the list's end.
            "MATCH (u:User) WITH u, [u] AS l DETACH DELETE l[u.missing] RETURN 1",
            "MATCH (u:User) WITH u, {k: u} AS m DETACH DELETE m['other'] RETURN 1",
            "MATCH (u:User) WITH u, {k: u} AS m DETACH DELETE m.other RETURN 1",
            "MATCH (u:User) WITH u, {k: u, j: null} AS m DETACH DELETE m.j RETURN 1",
            "MATCH (u:User) WITH collect(u) AS l FOREACH (i IN [7] | DETACH DELETE l[i]) RETURN 1",
        )) assertEquals("[1] leaving [[1,0]]", deleting(one, cypher).let { (g, l) -> "$g leaving $l" }, cypher)
    }

    @Test
    fun `each store's DELETE of a path reads its ids out of a list the rows give, not of a subquery in JSON_TABLE's argument`() {
        // Oracle's JSON_TABLE reads no table beside it from a subquery in its argument, which failed with ORA-00904 "R6"."ITEM".
        val sql = OracleCypherCompiler("g").compile("MATCH p = (:X)-->()-->() DETACH DELETE p").sql
        assertFalse(Regex("""JSON_TABLE\(JSON\('\[' \|\| TRIM\(BOTH ',' FROM \(SELECT""").containsMatchIn(sql), sql)
    }

    @Test
    fun `a node and a relationship deleted together, or a node named twice, are each deleted once`() {
        val related = listOf("CREATE (:User)-[:R]->(:V)")
        for (cypher in listOf(
            "MATCH (u:User)-[r]->(v) WITH u, v, {key: r} AS m DELETE m.key, u, v",
            "MATCH (u:User)-[r]->(v) WITH [u, v, r] AS l DELETE l[2], l[0], l[1]",
            "MATCH (u:User)-[r]->(v) WITH u, v, [u, u] AS l DETACH DELETE l[0], l[1], u, v",
            "MATCH (u:User)-[r]->(v) WITH u, v, [r] AS rels DELETE u, rels[0], v",
            "MATCH (u:User)-[r]->(v) WITH u, v, [u, v] AS l DETACH DELETE l[-1], u",
            // A relationship deleted already is deleted again as nothing, as in Neo4j.
            "MATCH (u:User)-[r]->(v) DELETE r WITH u, v, [r] AS l DELETE l[0], u, v",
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
        // A path through a node twice, and one of a variable length.
        val cycle = listOf("CREATE (a:X)-[:R]->(:N)-[:R]->(c:N) CREATE (c)-[:R]->(a)")
        assertEquals("[] leaving [[0,0]]", deleting(cycle, "MATCH p = (:X)-->()-->()-->() DELETE p").let { (g, l) -> "$g leaving $l" })
        assertEquals("[] leaving [[0,0]]", deleting(cycle, "MATCH p = (:X)-[*2]->() DETACH DELETE p").let { (g, l) -> "$g leaving $l" })
        assertContains(deleting(cycle, "MATCH p = (:X)-[*2]->() DELETE p").first, "A node is deleted that still has relationships")
        // A path of one node, and one carried past a write.
        assertEquals("[] leaving [[2,1]]", deleting(chain, "MATCH p = (:X) DETACH DELETE p").let { (g, l) -> "$g leaving $l" })
        assertEquals("[] leaving [[0,0]]", deleting(chain, "MATCH p = (x:X)-->()-->() SET x.k = 1 WITH p DELETE p").let { (g, l) -> "$g leaving $l" })
    }

    /** The graph drivine-cypher-spec#758's cases are measured on, on Neo4j 2026.10.2: `a` related to `b`, and `c` alone. */
    private val abc = listOf("CREATE (:U {k: 'a'})-[:R]->(:U {k: 'b'}), (:U {k: 'c'})")

    /** What [cypher] gives over [setup], [abc] unless given, and the keys of the nodes it leaves, then the relationships it leaves. */
    private fun deletingAbc(cypher: String, setup: List<String> = abc): String = SqliteStore().use { store ->
        setup.forEach { assertEquals("[]", store.run(it), it) }
        val given = store.run(cypher)
        "$given leaving ${store.run("MATCH (n:U) RETURN n.k ORDER BY n.k")} ${store.run("OPTIONAL MATCH ()-[r]->() RETURN count(r)")}"
    }

    @Test
    fun `head(), last(), coalesce(), startNode(), endNode() and a CASE that give a node or a relationship delete it, as Neo4j does`() {
        for ((cypher, left) in listOf(
            // Neo4j 2026.10.2's, each (drivine-cypher-spec#758).
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns DETACH DELETE head(ns)" to "[\"b\", \"c\"] [0]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns DETACH DELETE last(ns)" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U {k: 'c'}) DETACH DELETE coalesce(n)" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U {k: 'c'}) OPTIONAL MATCH (m:Nope) DETACH DELETE coalesce(m, n)" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U {k: 'c'}) DETACH DELETE CASE WHEN true THEN n END" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH head(collect(n)) AS h DETACH DELETE h" to "[\"b\", \"c\"] [0]",
            "MATCH (n:U {k: 'c'}) DELETE coalesce(null, n)" to "[\"a\", \"b\"] [1]",
            // Of a relationship.
            "MATCH ()-[r]->() WITH collect(r) AS rs DELETE head(rs)" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH ()-[r]->() WITH collect(r) AS rs DELETE last(rs)" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH ()-[r]->() WITH head(collect(r)) AS h DELETE h" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH ()-[r]->() DELETE coalesce(r)" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH ()-[r]->() OPTIONAL MATCH ()-[x:NONE]->() DELETE coalesce(x, null, r)" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH ()-[r]->() DELETE CASE WHEN true THEN r END" to "[\"a\", \"b\", \"c\"] [0]",
            // A CASE that gives a node on some rows and null on the others, and one of many results.
            "MATCH (n:U) DETACH DELETE CASE WHEN n.k = 'b' THEN n END" to "[\"a\", \"c\"] [0]",
            "MATCH (n:U) WITH n, [n] AS l DETACH DELETE CASE n.k WHEN 'a' THEN l[0] WHEN 'b' THEN null ELSE {k: n}.k END" to "[\"b\"] [0]",
            "MATCH (n:U) WITH n, [n] AS l DETACH DELETE CASE WHEN n.k = 'c' THEN l[0] END" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U) WITH CASE WHEN n.k = 'c' THEN {k: n} END AS m DETACH DELETE m.k" to "[\"a\", \"b\"] [1]",
            // Nested: an item of head() of a list of lists, last() of a list written, head() in a CASE and a coalesce() in a map.
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect([n]) AS l DETACH DELETE head(l)[0]" to "[\"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'}), (c:U {k: 'c'}) DETACH DELETE last([a, c])" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns DETACH DELETE CASE WHEN true THEN last(ns) END" to "[\"a\", \"b\"] [1]",
            "MATCH (n:U {k: 'c'}) OPTIONAL MATCH (m:Nope) DETACH DELETE {k: coalesce(m, n)}.k" to "[\"a\", \"b\"] [1]",
            // An empty list's head() and an endpoint of no relationship are null, and delete nothing.
            "MATCH (n:Nope) WITH collect(n) AS ns DETACH DELETE head(ns), last(ns) RETURN 1" to "[\"a\", \"b\", \"c\"] [1]",
            "OPTIONAL MATCH (m:Nope) DETACH DELETE coalesce(m, null) RETURN 1" to "[\"a\", \"b\", \"c\"] [1]",
            // An endpoint of a relationship the statement deleted is a node of no identity, which deletes nothing (drivine-cypher-spec#765).
            "MATCH ()-[r]->() DELETE r WITH r DELETE startNode(r) RETURN 1" to "[\"a\", \"b\", \"c\"] [0]",
        )) {
            val given = if (cypher.endsWith("RETURN 1")) "[1]" else "[]"
            assertEquals("$given leaving $left", deletingAbc(cypher), cypher)
            for (compiler in compilers) assertTrue(compiler.compile(cypher).sql.contains("DELETE FROM g_"), "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a CASE's condition, coalesce()'s test and an index that read the graph are worked out once for the row, before anything is deleted`() {
        // Neo4j 2026.10.2's. Read again once the relationships were deleted, each took a's CASE or coalesce() branch too.
        for ((cypher, left) in listOf(
            "MATCH (a:U {k: 'a'})-[r]->() DETACH DELETE CASE WHEN COUNT { (a)-->() } > 0 THEN r ELSE a END" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->() DELETE CASE WHEN type(r) = 'R' THEN r ELSE a END" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->() DELETE CASE type(r) WHEN 'R' THEN r ELSE a END" to "[\"a\", \"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->() DETACH DELETE coalesce(r, a)" to "[\"a\", \"b\", \"c\"] [0]",
            // Neo4j 2026.10.2's: a graph read and an index see the graph as it was before the DELETE, whatever the items' order.
            "MATCH (a:U {k: 'a'})-[r]->(b) DETACH DELETE r, CASE WHEN type(r) = 'R' THEN a ELSE b END" to "[\"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->(b) DETACH DELETE r, CASE WHEN COUNT { (a)-->() } > 0 THEN a ELSE b END" to "[\"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->(b) DETACH DELETE CASE WHEN COUNT { (a)-->() } > 0 THEN a ELSE b END, r" to "[\"b\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->(b) WITH a, r, [a, b] AS l DETACH DELETE r, l[COUNT { (a)-->() }]" to "[\"a\", \"c\"] [0]",
            "MATCH (a:U {k: 'a'})-[r]->(b) WITH a, r, [a, b] AS l DETACH DELETE l[COUNT { (a)-->() }], r" to "[\"a\", \"c\"] [0]",
            // An endpoint read in a WITH is a node.
            "MATCH ()-[r]->() WITH r, [startNode(r)] AS l DETACH DELETE r, l[0]" to "[\"b\", \"c\"] [0]",
        )) assertEquals("[] leaving $left", deletingAbc(cypher), cypher)
    }

    @Test
    fun `a CASE's condition is worked out before the DELETE over all the rows, and in a FOREACH or a CALL for each row after the rows before it`() {
        // Neo4j 2026.10.2's, over a and b related each way. A DELETE of the statement's own reads COUNT of each row before any
        // row deletes, so both go; in a FOREACH or a CALL, the first row's a takes both relationships, and b's COUNT is then 0.
        val cycle = listOf("CREATE (a:U {k: 'a'})-[:R]->(:U {k: 'b'})-[:R]->(a), (:U {k: 'c'})")
        for ((cypher, left) in listOf(
            "MATCH (x)-[r]->() DETACH DELETE CASE WHEN COUNT { (x)-->() } > 0 THEN x END" to "[\"c\"] [0]",
            "MATCH (x)-[r]->() FOREACH (_ IN [1] | DETACH DELETE CASE WHEN COUNT { (x)-->() } > 0 THEN x END)" to "[\"b\", \"c\"] [0]",
            "MATCH (x)-[r]->() CALL (x) { DETACH DELETE CASE WHEN COUNT { (x)-->() } > 0 THEN x END }" to "[\"b\", \"c\"] [0]",
        )) assertEquals("[] leaving $left", deletingAbc(cypher, cycle), cypher)
    }

    @Test
    fun `a DETACH DELETE of startNode() or endNode(), or a DELETE of one beside another value that may delete a relationship, is refused`() {
        // Neo4j reads the endpoint of a relationship an earlier item deleted as null, and before otherwise: `r, startNode(r)` keeps
        // the node, `startNode(r), r` deletes it, and which item takes r first only the row may tell, as in `l[0], startNode(r)`.
        for (cypher in listOf(
            "MATCH ()-[r]->() DETACH DELETE r, startNode(r)",
            "MATCH ()-[r]->() DETACH DELETE startNode(r), r",
            "MATCH ()-[r]->() DELETE r, endNode(r)",
            "MATCH ()-[r]->() WITH r, [r] AS l DETACH DELETE l[0], startNode(r)",
            "MATCH (a)-[r]->(b) DETACH DELETE r, coalesce(startNode(r), b)",
            "MATCH (a)-[r]->(b) WITH a, r, {k: a} AS m DETACH DELETE m.k, CASE WHEN true THEN endNode(r) END, r",
            "MATCH ()-[r]->() FOREACH (x IN [1] | DETACH DELETE startNode(r), r)",
            // A DETACH DELETE of a node takes its relationships with it: b takes r, and then startNode(r) reads null on Neo4j.
            "MATCH ()-[r]->(b) DETACH DELETE b, startNode(r)",
            "MATCH ()-[r]->() DETACH DELETE startNode(r), endNode(r)",
            "MATCH (a)-[r]->() DETACH DELETE a, coalesce(endNode(r))",
            // Any DETACH DELETE of an endpoint: one row's may take another row's relationship first, which Neo4j reads as null then.
            "MATCH ()-[r]->() DETACH DELETE startNode(r)",
            "MATCH ()-[r]->() DETACH DELETE endNode(r)",
            "MATCH (a)-[r]->(b) DETACH DELETE CASE WHEN true THEN startNode(r) ELSE b END",
            "MATCH (a)-[r]->(b) DETACH DELETE coalesce(startNode(r), b)",
            "MATCH ()-[r]->(b) DETACH DELETE startNode(r), b",
            "OPTIONAL MATCH ()-[r:NONE]->() DETACH DELETE startNode(r)",
            // A plain DELETE whose own item may delete a relationship: on Neo4j the row that deletes r first leaves another row's
            // startNode(r) null, so a stays where the rows come in this order, and goes in the other.
            "MATCH ()-[r]->() UNWIND [1, 2] AS i WITH i, r ORDER BY i DELETE CASE WHEN i = 1 THEN r ELSE startNode(r) END",
            "MATCH ()-[r]->() DELETE coalesce(r, startNode(r))",
            "MATCH ()-[r]->() DELETE [r, startNode(r)][0]",
        )) for (compiler in compilers) {
            assertEquals(
                "A DETACH DELETE of startNode() or endNode(), or a DELETE of one beside another value that may delete a relationship, is Cypher, and is not compiled to SQL yet.",
                assertThrows<CompilerException> { compiler.compile(cypher) }.message, "${compiler::class.simpleName}: $cypher",
            )
        }
    }

    @Test
    fun `head() of a list of lists is refused as its item 0 is`() {
        for (cypher in listOf("MATCH (n) WITH collect([n]) AS l DETACH DELETE head(l)", "MATCH (n) WITH collect([n]) AS l DETACH DELETE l[0]")) for (compiler in compilers) {
            assertEquals("DELETE takes a node, a relationship or a path, not a list, as in Neo4j.", assertThrows<CompilerException> { compiler.compile(cypher) }.message, "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a plain DELETE of startNode() whose node still has a relationship fails, and deletes nothing`() {
        // Neo4j 2026.10.2 fails it too ("edges still exist").
        for (cypher in listOf(
            "MATCH ()-[r]->() DELETE startNode(r)",
            "MATCH ()-[r]->() DELETE endNode(r)",
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns DELETE head(ns)",
            "MATCH (n:U {k: 'a'}) DELETE coalesce(null, n)",
            "MATCH (n:U {k: 'b'}) DELETE CASE WHEN true THEN n END",
            "MATCH (n:U) WITH n ORDER BY n.k WITH head(collect(n)) AS h DELETE h",
        )) {
            val given = deletingAbc(cypher)
            assertContains(given, "A node is deleted that still has relationships", message = cypher)
            assertTrue(given.endsWith(" leaving [\"a\", \"b\", \"c\"] [1]"), "$cypher: $given")
        }
    }

    @Test
    fun `head(), last(), coalesce(), startNode() and a CASE still return what they did`() {
        for ((cypher, rows) in listOf(
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns RETURN head(ns)" to "[{\"k\":\"a\"}]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH collect(n) AS ns RETURN last(ns)" to "[{\"k\":\"c\"}]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH head(collect(n)) AS h RETURN h" to "[{\"k\":\"a\"}]",
            "MATCH (n:U) WITH n ORDER BY n.k WITH head(collect(n)) AS h RETURN h.k" to "[\"a\"]",
            "MATCH (n:U {k: 'c'}) RETURN coalesce(n)" to "[{\"k\":\"c\"}]",
            "MATCH (n:U {k: 'c'}) OPTIONAL MATCH (m:Nope) RETURN coalesce(m, n)" to "[{\"k\":\"c\"}]",
            "MATCH (n:U {k: 'c'}) RETURN coalesce(null, n)" to "[{\"k\":\"c\"}]",
            "MATCH ()-[r]->() RETURN [startNode(r).k, endNode(r).k]" to "[[\"a\",\"b\"]]",
            "MATCH (n:U {k: 'c'}) RETURN CASE WHEN true THEN n END" to "[{\"k\":\"c\"}]",
        )) assertEquals("$rows leaving [\"a\", \"b\", \"c\"] [1]", deletingAbc(cypher), cypher)
    }

    @Test
    fun `a node or a relationship a list or a map holds is still deleted past a write that carries it, in a FOREACH and in a CALL`() {
        val related = listOf("CREATE (:User)-[:R]->(:V)")
        for (cypher in listOf(
            "MATCH (u:User)-[r]->(v) WITH u, {key: r} AS m SET u.x = 1 WITH m DELETE m.key",
            "MATCH (u:User)-[r]->(v) WITH u, {key: r} AS m CREATE (:W) WITH m DELETE m.key",
            "MATCH (u:User)-[r]->(v) WITH collect(r) AS l FOREACH (x IN [1] | DELETE l[0])",
            "MATCH (u:User)-[r]->(v) WITH {key: r} AS m CALL (m) { DELETE m.key }",
            // A list or a map a CALL returns.
            "MATCH (u:User)-[r]->(v) CALL (r) { RETURN {k: r} AS m } DELETE m.k",
            "MATCH (u:User)-[r]->(v) CALL (r) { RETURN [r] AS l } DELETE l[0]",
        )) {
            val (given, left) = deleting(related, cypher)
            assertEquals("[]", given, cypher)
            assertTrue(left.endsWith(",0]]"), "$cypher left $left")
        }
    }

    @Test
    fun `each value built of nodes and relationships alone is deleted by its id`() {
        val related = listOf("CREATE (:User {k: 1})-[:R]->(:V)")
        for ((cypher, left) in listOf(
            // A variable bound to a node or a relationship, beside an expression.
            "MATCH (u:User)-[r]->(v) WITH u, v, [r] AS l DELETE l[0], u, v" to "[[0,0]]",
            // A list written, of nodes, of a node and a relationship, and with a null written.
            "MATCH (u:User)-[r]->(v) DETACH DELETE [u][0]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) DETACH DELETE {k: v}.k" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH r, [u, v] AS l DETACH DELETE l[0]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH [u, r, v] AS l DELETE l[1]" to "[[2,0]]",
            "MATCH (u:User)-[r]->(v) WITH [null, r] AS l DELETE l[1]" to "[[2,0]]",
            // A map written, and nested in a list and in a map.
            "MATCH (u:User)-[r]->(v) WITH {a: u, b: v, c: null} AS m DETACH DELETE m.b" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH [{a: r}, {a: null}] AS l DELETE l[0].a" to "[[2,0]]",
            "MATCH (u:User)-[r]->(v) WITH {a: [u, v]} AS m DETACH DELETE m['a'][1]" to "[[1,0]]",
            // collect(), DISTINCT or not, of a node, of a relationship and of a map of one.
            "MATCH (u:User)-[r]->(v) WITH collect(r) AS l DELETE l[0]" to "[[2,0]]",
            "MATCH (u:User)-[r]->(v) WITH collect(DISTINCT u) AS l DETACH DELETE l[0]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH collect({k: v}) AS l DETACH DELETE l[0].k" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH collect(DISTINCT {k: v}) AS l DETACH DELETE l[0]['k']" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH {k: collect([u, v])} AS m DETACH DELETE m.k[0][1]" to "[[1,0]]",
            // An index by a parameter, by an expression and from the end, and a key by a parameter.
            "MATCH (u:User)-[r]->(v) WITH u, [u, v] AS l DETACH DELETE l[\$i]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH u, [u, v] AS l DETACH DELETE l[u.k]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH [u, v] AS l DETACH DELETE l[-1]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH {a: u, b: v} AS m DETACH DELETE m[\$k]" to "[[1,0]]",
            // Carried by a WITH again, by a CALL's RETURN, and by a UNION in CALL { … } whose queries build it alike.
            "MATCH (u:User)-[r]->(v) WITH {a: u, b: v} AS m WITH m.b AS x, m DETACH DELETE m.a" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) WITH {k: [v]} AS m WITH m AS n DETACH DELETE n.k[0]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) CALL (v) { RETURN {k: [v]} AS m } DETACH DELETE m.k[0]" to "[[1,0]]",
            "MATCH (u:User)-[r]->(v) CALL (u, v) { RETURN {k: u} AS m UNION RETURN {k: v} AS m } DETACH DELETE m.k" to "[[0,0]]",
            "MATCH (u:User)-[r]->(v) CALL (v) { RETURN {k: [v]} AS m UNION RETURN {k: [null]} AS m } DETACH DELETE m.k[0]" to "[[1,0]]",
            // A list of nodes or relationships, however it is made, holds nothing else, by its kind: a WITH carries it so.
            "MATCH (u:User)-[r]->(v) WITH collect(v) AS ns WITH ns + ns AS l DETACH DELETE l[0]" to "[[1,0]]",
            "MATCH p = (u:User)-[r]->(v) WITH nodes(p) AS ns, relationships(p) AS rs DELETE rs[0], ns[1], ns[0]" to "[[0,0]]",
            "MATCH (u:User)-[r]->(v) WITH collect(v) AS ns WITH [x IN ns WHERE x.k IS NULL] AS l DETACH DELETE l[0]" to "[[1,0]]",
            // An UNWIND of a list of nodes binds a node, deleted as a variable is.
            "MATCH (n) WITH collect(n) AS ns UNWIND ns AS x WITH x WHERE x.k = 1 DETACH DELETE x" to "[[1,0]]",
        )) {
            val (given, counts) = deleting(related, cypher, mapOf("i" to 1L, "k" to "b"))
            assertEquals("[] leaving $left", "$given leaving $counts", cypher)
        }
    }

    @Test
    fun `each expression that builds no value of nodes and relationships alone is refused as not compiled yet`() {
        for (cypher in listOf(
            // Expression.Parameter, a list given and a map given.
            "MATCH (n) DELETE \$l[0]",
            "MATCH (n) DELETE \$m.k",
            // Expression.Property of a node, read further, and of a value of open kind.
            "MATCH (n) WITH {k: n} AS m DELETE m.k.x",
            "MATCH (n) WITH n.m AS m DELETE m.k",
            // Expression.MapProjection.
            "MATCH (n) WITH n {k: n} AS m DETACH DELETE m.k",
            "MATCH (n) WITH {k: n} AS x WITH x {.k} AS m DETACH DELETE m.k",
            // Expression.Binary: a list's +.
            "MATCH (n) DETACH DELETE ([n] + [n])[0]",
            // Expression.Unary.
            "MATCH (n) DETACH DELETE -n.x",
            // Expression.Index of what is built of no nodes and relationships alone, as of a slice.
            "MATCH (n) DETACH DELETE [n, 1][0]",
            // Expression.Slice.
            "MATCH (n) WITH collect(n) AS ns DETACH DELETE ns[0..1][0]",
            // Expression.Function but collect(), head(), last(), coalesce(), startNode() and endNode() of what is built of nodes and
            // relationships alone: of a list of many kinds, of a value of open kind, of a list of lists, and a function that may give a node.
            "MATCH (n) DETACH DELETE head([n, 1])",
            "MATCH (n) WITH n.l AS l DETACH DELETE last(l)",
            "MATCH (n) DETACH DELETE coalesce(n, 1)",
            "MATCH (n) DETACH DELETE coalesce(n, [n])",
            "MATCH (n) DETACH DELETE coalesce(null)",
            "MATCH (n) WITH collect(n) AS ns DETACH DELETE head(tail(ns))",
            "MATCH (n) WITH collect(n) AS ns DETACH DELETE reverse(ns)[0]",
            // A variable a WITH binds to head() of what is no list of nodes or relationships, or to coalesce() of a node.
            "MATCH (n) WITH head([n, 1]) AS h DETACH DELETE h",
            "MATCH (n) WITH coalesce(n, 1) AS h DETACH DELETE h",
            // Expression.Case of results built apart, or of a value of many kinds.
            "MATCH (n) DETACH DELETE CASE WHEN true THEN n ELSE 1 END",
            "MATCH (n) DETACH DELETE CASE WHEN true THEN n ELSE [n] END",
            "MATCH (n) DETACH DELETE CASE WHEN true THEN [n, 1][0] END",
            "MATCH (n) DETACH DELETE CASE WHEN true THEN null END",
            // Expression.ListComprehension.
            "MATCH (n) DETACH DELETE [x IN [n] | x][0]",
            // Expression.Subquery's COUNT, an integer Neo4j refuses as it plans the statement.
            "MATCH (n) DELETE COUNT { (n)-->() }",
            "MATCH (n) DELETE COUNT { MATCH (n)-->(m) RETURN m }",
            // Expression.PatternComprehension.
            "MATCH (n) DETACH DELETE [(n)-->(m) | m][0]",
            // A value built of no nodes and relationships alone that a WITH, a CALL's RETURN or a UNION carries.
            "MATCH (n) WITH [n, 1] AS l WITH l AS x DETACH DELETE x[0]",
            "MATCH (n) CALL (n) { RETURN [n, 1] AS l } DETACH DELETE l[0]",
            "MATCH (n) CALL (n) { RETURN {k: n} AS l UNION RETURN {k: 1} AS l } DETACH DELETE l.k",
            "MATCH (n) CALL (n) { RETURN {k: n} AS l UNION RETURN {k: [n]} AS l } DETACH DELETE l.k",
            // UNION ALL: a UNION of a map that may hold a node it keeps no identity of is refused before (liberation-data/drivine-cypher-spec#931).
            "MATCH (n) CALL (n) { RETURN {k: n} AS l UNION ALL WITH coalesce({k: n}) AS x RETURN x AS l } DETACH DELETE l.k",
            // A list of nodes that may give what is no node: a coalesce() of one, and a comprehension of their properties.
            "OPTIONAL MATCH p = (n)-->() WITH coalesce(nodes(p), [1]) AS l DELETE l[0]",
            "MATCH (n) WITH collect(n) AS ns WITH [x IN ns | x.k] AS l DELETE l[0]",
            // An UNWIND of a list that holds lists or maps of nodes, which carries no identity.
            "MATCH (n) UNWIND [[n]] AS l DETACH DELETE l[0]",
            // A WITH that carries a value built of nodes alone, where no DELETE takes an expression.
            "MATCH (n) WITH {k: n} AS m WITH m.k AS x DETACH DELETE x",
            "MATCH (n) WITH n, null AS x DELETE x",
        )) refused(cypher, mapOf("l" to listOf(1L), "m" to mapOf("k" to 1L)))
        // Expression.Reduce, which Oracle refuses in a statement that writes in any case.
        val reduced = "MATCH (n) DETACH DELETE reduce(a = [], x IN [n] | a + [x])[0]"
        for (compiler in compilers) assertContains(
            listOf(notBuilt, "reduce() does not run on Oracle in a statement that writes: its block calls no function of its own from SQL."),
            assertThrows<CompilerException> { compiler.compile(reduced) }.message, "${compiler::class.simpleName}: $reduced",
        )
        // Of known kinds, refused as Neo4j refuses them, not as not compiled yet: Expression.HasLabels, a property of a node,
        // Expression.PatternPredicate, Expression.Exists, Expression.Quantifier and Expression.Subquery's EXISTS.
        for (compiler in compilers) for (cypher in listOf(
            "MATCH (n) DELETE n:Person",
            "MATCH (n) DELETE n.x",
            "MATCH (n) DELETE (n)-->()",
            "MATCH (n) DELETE exists { (n)-->() }",
            "MATCH (n) DELETE any(x IN [n] WHERE x.k = 1)",
            "MATCH (n) DELETE EXISTS { MATCH (n)-->() }",
        )) {
            val message = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher) }.message!!
            assertFalse(message.contains("is not compiled to SQL yet"), "${compiler::class.simpleName}: $cypher: $message")
        }
    }

    @Test
    fun `nodes of equal properties in a list or a map are told apart by DISTINCT, grouping and collect(DISTINCT), and each deleted`() {
        val twins = listOf("CREATE (:User {k: 1}), (:User {k: 1})")
        for (cypher in listOf(
            "MATCH (u:User) WITH DISTINCT {k: u} AS m DELETE m.k",
            "MATCH (u:User) WITH [u] AS l, count(*) AS c DELETE l[0]",
            "MATCH (u:User) WITH collect(DISTINCT {k: u}) AS l DELETE l[0].k, l[1].k",
        )) assertEquals("[] leaving [[0,0]]", deleting(twins, cypher).let { (g, l) -> "$g leaving $l" }, cypher)
    }

    @Test
    fun `a node or a relationship whose property is named as an identity's key is still deleted by its id`() {
        for ((setup, cypher) in listOf(
            "CREATE (:User {` node`: 1})" to "MATCH (u:User) WITH {key: u} AS m DELETE m.key",
            "CREATE (:User {` relationship`: 1})" to "MATCH (u:User) WITH {key: [u]} AS m DELETE m.key[0]",
            "CREATE ()-[:R {` relationship`: 1}]->()" to "MATCH ()-[r]->() WITH {key: r} AS m DELETE m.key",
            "CREATE ()-[:R {` node`: 1}]->()" to "MATCH ()-[r]->() WITH [{key: r}] AS l DELETE l[0].key",
        )) assertEquals("[] leaving ${if ("-[" in setup) "[[2,0]]" else "[[0,0]]"}", deleting(listOf(setup), cypher).let { (g, l) -> "$g leaving $l" }, cypher)
    }

    @Test
    fun `a list of paths is still refused as not compiled yet`() {
        // Delete5 [7]: a list of paths waits for typed paths (liberation-data/drivine-cypher-spec#163).
        val cypher = "MATCH p = (:User)-[r]->(:User) WITH {key: collect(p)} AS pathColls DELETE pathColls.key[0], pathColls.key[1]"
        for (compiler in compilers) assertEquals(
            "A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).",
            assertThrows<CompilerException> { compiler.compile(cypher) }.message, "${compiler::class.simpleName}: $cypher",
        )
    }

    @Test
    fun `a statement whose DELETEs take variables alone carries no identity in its rows`() {
        for (compiler in compilers) for (cypher in listOf(
            "MATCH (n) WITH n, {k: n} AS m DELETE n RETURN m",
            "MATCH (n) WITH n, [n] AS l SET n.x = 1 WITH n, l DETACH DELETE n RETURN size(l)",
        )) assertFalse(compiler.compile(cypher).sql.contains("v2i"), "${compiler::class.simpleName}: $cypher")
    }

    @Test
    fun `each store's DELETE of a list's item reads its id from the list alone, not from the item's row`() {
        // Read from the row, of an index bound in a subquery of its own, under the IN the ids are read from, Oracle (23.26) read
        // the row as more than one row (ORA-01427).
        val rowRead = Regex("\\(SELECT (\\w+)\\.(nid|eid) FROM g_(node|edge) \\1 WHERE")
        for (cypher in listOf(
            // Of nodes and of relationships, by an index worked out, from the end, past either end and by a parameter.
            "MATCH (n) WITH n ORDER BY n.k WITH collect(n) AS l DETACH DELETE l[-10], l[4]",
            "MATCH (n) WITH n ORDER BY n.k WITH collect(n) AS l DETACH DELETE l[-1], l[0 + 1]",
            "MATCH ()-[r]->() WITH collect(r) AS l DELETE l[-1], l[0 + 1]",
            "MATCH (n) WITH collect(n) AS l DETACH DELETE l[size(l) - 1]",
            "MATCH (n) WITH collect(n) AS l DETACH DELETE l[\$i]",
            "MATCH ()-[r]->() WITH collect(r) AS l DELETE l[\$i]",
            "MATCH p = ()-[r]->() WITH nodes(p) AS ns, relationships(p) AS rs DELETE rs[0], ns[1], ns[0]",
            // Nested in a map and in a list, read by its identity.
            "MATCH (n) WITH {k: collect(n)} AS m DETACH DELETE m.k[size(m.k) - 1]",
            "MATCH ()-[r]->() WITH {k: [collect(r)]} AS m DELETE m.k[0][-1]",
        )) for (compiler in compilers) {
            val sql = compiler.compile(cypher, mapOf("i" to 1L)).sql
            assertContains(sql, "DELETE FROM g_", message = "${compiler::class.simpleName}: $cypher")
            assertFalse(rowRead.containsMatchIn(sql), "${compiler::class.simpleName}: $cypher")
        }
        // On Oracle, an index worked out is still bound once, in a subquery of its own.
        for (cypher in listOf(
            "MATCH (n) WITH n ORDER BY n.k WITH collect(n) AS l DETACH DELETE l[-10], l[4]",
            "MATCH (n) WITH n ORDER BY n.k WITH collect(n) AS l DETACH DELETE l[-1], l[0 + 1]",
            "MATCH ()-[r]->() WITH collect(r) AS l DELETE l[-1], l[0 + 1]",
        )) {
            val sql = OracleCypherCompiler("g").compile(cypher).sql
            val delete = sql.substring(sql.indexOf("DELETE FROM g_")).substringBefore(";\n")
            assertContains(delete, "'\$[\$i]' PASSING CASE WHEN ", message = cypher)
            assertContains(delete, Regex("\\) sh\\d+\\)"), cypher)
        }
        // The id of a parameter's index, as Postgres reads it from the list.
        val postgres = PostgresCypherCompiler("g")
        assertContains(
            postgres.compile("MATCH (n) WITH collect(n) AS l DETACH DELETE l[\$i]", mapOf("i" to 1L)).sql,
            "DELETE FROM g_node WHERE nid IN (SELECT CAST((NULLIF((r4.item -> 'v1'), 'null'::jsonb) -> CAST(NULLIF((cy_params -> 'i'), 'null'::jsonb) #>> '{}' AS int)) #>> '{}' AS bigint)\n",
        )
        assertContains(
            postgres.compile("MATCH ()-[r]->() WITH collect(r) AS l DELETE l[\$i]", mapOf("i" to 1L)).sql,
            "DELETE FROM g_edge WHERE eid IN (SELECT CAST((NULLIF((r6.item -> 'v1'), 'null'::jsonb) -> CAST(NULLIF((cy_params -> 'i'), 'null'::jsonb) #>> '{}' AS int)) #>> '{}' AS bigint)\n",
        )
    }

    @Test
    fun `a DELETE of an index worked out of the list compiles to a statement of tens of kilobytes on each store`() {
        // Each value written out where it was read, with none bound in a subquery, Oracle's was 600 kB, and 1.1 MB in a map.
        for (cypher in listOf(
            "MATCH (n) WITH collect(n) AS l DETACH DELETE l[size(l) - 1]",
            "MATCH (n) WITH {k: collect(n)} AS m DETACH DELETE m.k[size(m.k) - 1]",
        )) for (compiler in compilers) {
            val size = compiler.compile(cypher).sql.length
            assertTrue(size < 60_000, "${compiler::class.simpleName}: $cypher is $size characters")
        }
    }

    @Test
    fun `a DELETE of a value that calls rand() or randomUUID() is refused as not compiled yet, and one a clock gives is deleted`() {
        // Each read of the value worked it out anew: [b, r] gave its node's ids and its relationship's each their own index, so
        // deleted neither or, with DETACH, both; and a plain DELETE tested one node for relationships and deleted another,
        // relationships and all, or none.
        for (cypher in listOf(
            "MATCH (u:User) WITH collect(u) AS l DETACH DELETE l[toInteger(rand() * 8) - 4]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[toInteger(rand() * 2)]",
            "MATCH (u:User) WITH u ORDER BY u.k WITH collect(u) AS l DELETE l[toInteger(rand() * 2)]",
            "MATCH (u:User) WITH {k: collect(u)} AS m DETACH DELETE m.k[CASE WHEN randomUUID() < 'g' THEN 0 END]",
            "MATCH (u:User) WITH {a: u} AS m DETACH DELETE m[CASE WHEN rand() < 0.5 THEN 'a' END]",
            "MATCH (u:User) WITH collect(u) AS l DETACH DELETE {k: l[toInteger(rand() * 2)]}.k",
            "MATCH (u:User) WITH collect(u) AS l DETACH DELETE l[size([x IN l WHERE rand() < 0.5])]",
            // In a subquery, and in a pattern's own properties, where holdsAnew() does not look: COUNT { … } gave the node's ids
            // and the relationship's each their own count, and deleted neither.
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[COUNT { MATCH (x:User) WHERE rand() < 0.5 }]",
            "MATCH (u:User) WITH collect(u) AS l DETACH DELETE l[CASE WHEN EXISTS { MATCH (x) WHERE rand() < 0.5 } THEN 0 END]",
            "MATCH (u:User) WITH collect(u) AS l DETACH DELETE l[size([(x)-->(y {k: toInteger(rand() * 2)}) | y])]",
        )) for (compiler in compilers) assertEquals(
            "A DELETE of a value that calls rand() or randomUUID() is Cypher, and is not compiled to SQL yet.",
            assertThrows<CompilerException> { compiler.compile(cypher) }.message, "${compiler::class.simpleName}: $cypher",
        )
        // Made first in a WITH, it is one value for the row, and one node is deleted.
        val pair = listOf("CREATE (:User {k: 'a'})-[:R]->(:Other), (:User {k: 'b'})")
        repeat(10) {
            val (given, left) = deleting(pair, "MATCH (u:User) WITH u ORDER BY u.k WITH collect(u) AS l WITH l, toInteger(rand() * 2) AS i DETACH DELETE l[i]")
            assertEquals("[]", given)
            assertContains(setOf("[[2,0]]", "[[2,1]]"), left)
        }
        // A clock, which each store reads once for the statement, as Neo4j deletes by one: exactly one of a node and a
        // relationship goes, whichever the moment picks; and so with a time zone, in a subquery, and a temporal built of
        // arguments, which reads none.
        repeat(10) {
            for (index in listOf("datetime().microsecond % 2", "toInteger(timestamp()) % 2", "localtime.statement().nanosecond % 2")) {
                val (given, left) = deleting(pair, "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[$index]")
                assertEquals("[]", given, index)
                assertContains(setOf("[[2,0]]", "[[3,0]]"), left, index)
            }
        }
        // On Postgres and Oracle, which no test here runs, each read of the clock, .realtime() too, is of the one moment: Postgres's
        // statement_timestamp(), within the one function the write is, never clock_timestamp(); Oracle's NOW, read once as the
        // block starts.
        for (index in listOf("datetime().microsecond % 2", "toInteger(timestamp()) % 2", "localtime.statement().nanosecond % 2", "datetime.realtime().microsecond % 2")) {
            val cypher = "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[$index]"
            val postgres = PostgresCypherCompiler("g").compile(cypher).sql
            val body = postgres.substringAfter("\$cy\$\n").substringBefore("\n\$cy\$;")
            assertContains(body, "statement_timestamp()", message = cypher)
            assertFalse(Regex("clock_timestamp|timeofday|\\bnow\\(").containsMatchIn(postgres), cypher)
            assertEquals(0, postgres.replace(body, "").split("statement_timestamp()").size - 1, cypher)
            val oracle = OracleCypherCompiler("g").compile(cypher).sql
            assertEquals(1, oracle.split("SYSTIMESTAMP").size - 1, cypher)
            assertContains(oracle, "BEGIN\n    SELECT CAST(SYS_EXTRACT_UTC(SYSTIMESTAMP) AS TIMESTAMP) INTO cy_now FROM DUAL;\n", message = cypher)
        }
        for (cypher in listOf(
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[date.transaction('Z').day % 2]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[date().day % 2]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[COUNT { MATCH (x:User) WHERE datetime.realtime().microsecond < 500000 }]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l, datetime().microsecond % 2 AS i DETACH DELETE l[i]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[date('2026-12-15').day % 2]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[datetime({year: 2020}).month % 2]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[duration('P1D').days % 2]",
        )) for (compiler in compilers) compiler.compile(cypher)
    }

    @Test
    fun `an index or a key that reads the graph is worked out once for the row, before anything is deleted, as Neo4j works it out`() {
        // drivine-cypher-spec#852: the index was worked out for the relationships' ids, and again for the nodes' once those
        // relationships were gone. Here it is 1 for the row, so r alone is deleted: worked out again, it was 0, and b went too.
        val pair = listOf("CREATE (:User {k: 'a'})-[:R]->(:Other), (:User {k: 'b'})")
        listOf(
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[COUNT { (a)-->() }]",
            // A clock beside the graph read: the clock is read once for the statement, and the index held once for the row.
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[COUNT { (a)-->() } + datetime().year - datetime().year]",
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[size([(a)-->(x) | x])]",
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[CASE WHEN (a)-->() THEN 1 ELSE 0 END]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[COUNT { MATCH ()-[:R]->() }]",
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[CASE WHEN EXISTS { (a)-->() } THEN 1 ELSE 0 END]",
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[size([x IN [a] WHERE (x)-->()])]",
            "MATCH (a:User)-[r]->(b) WITH a, {k: [b, r]} AS m DETACH DELETE m.k[COUNT { (a)-->() }]",
            "MATCH (a:User)-[r]->(b) WITH a, {k: b, j: r} AS m DETACH DELETE m[CASE WHEN (a)-->() THEN 'j' ELSE 'k' END]",
            "MATCH (a:User)-[r]->(b) WITH a, [[b, r]] AS l DETACH DELETE l[COUNT { (a)-->() } - 1][COUNT { (a)-->() }]",
            // In a FOREACH, and in a CALL { … }.
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l FOREACH (x IN [1] | DETACH DELETE l[COUNT { (a)-->() } * x])",
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l CALL (a, l) { DETACH DELETE l[COUNT { (a)-->() }] }",
            // A relationship's own property, read of a relationship the DELETE takes away.
            "MATCH (a:User)-[r]->(b) SET r.i = 1 WITH r, [b, r] AS l DETACH DELETE l[coalesce(r.i, 0)]",
            // The type of a relationship a map holds, read of the relationships' table by its id.
            "MATCH (a:User)-[r]->(b) WITH {x: r} AS m, [b, r] AS l DETACH DELETE l[CASE WHEN type(m.x) = 'R' THEN 1 ELSE 0 END]",
            // The workaround, and an index that reads nothing.
            "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l WITH a, l, COUNT { (a)-->() } AS i DETACH DELETE l[i]",
            "MATCH (a:User)-[r]->(b) WITH [b, r] AS l DETACH DELETE l[1]",
        ).let { statements ->
            for (cypher in statements) for (compiler in compilers) assertTrue(compiler.compile(cypher).sql.isNotEmpty(), "${compiler::class.simpleName}: $cypher")
            // Each statement's answer, so a failure names every statement that fails.
            assertEquals(
                statements.joinToString("\n") { "$it: [] leaving [[3,0]]" },
                statements.joinToString("\n") { cypher -> "$cypher: " + deleting(pair, cypher).let { (given, left) -> "$given leaving $left" } },
            )
        }
        // The rows after it are the rows before it, and hold no name of the index's.
        assertEquals(
            "[1]",
            deleting(pair, "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[COUNT { (a)-->() }] RETURN count(*)").first,
        )
        assertEquals(
            "[[{\"k\":\"a\"},[{},{}]]]",
            deleting(pair, "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DETACH DELETE l[COUNT { (a)-->() }] RETURN *").first,
        )
        // The WITH that holds the index keeps the rows' order, and the SKIP or LIMIT before it; each of two DELETEs holds its own.
        val two = listOf("CREATE (:User {k: 'a'})-[:R]->(:Other), (:User {k: 'c'})-[:R]->(:Other)")
        assertEquals(
            listOf("[\"c\", \"a\"] leaving [[4,0]]", "[\"c\"] leaving [[4,1]]", "[\"a\"] leaving [[4,1]]", "[1] leaving [[4,0]]"),
            listOf(
                "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l ORDER BY a.k DESC DETACH DELETE l[COUNT { (a)-->() }] RETURN a.k",
                "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l ORDER BY a.k DESC LIMIT 1 DETACH DELETE l[COUNT { (a)-->() }] RETURN a.k",
                "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l ORDER BY a.k DESC SKIP 1 DETACH DELETE l[COUNT { (a)-->() }] RETURN a.k",
                "MATCH (a:User {k: 'a'})-[r]->(b), (c:User {k: 'c'})-[s]->(d) WITH a, c, [b, r] AS l, [d, s] AS m " +
                    "DETACH DELETE l[COUNT { (a)-->() }] DETACH DELETE m[COUNT { (c)-->() }] RETURN count(*)",
            ).map { cypher -> deleting(two, cypher).let { (given, left) -> "$given leaving $left" } },
        )
        // A plain DELETE of a node that still has its relationship, as the index picks it before anything is deleted, fails as on Neo4j.
        assertContains(
            deleting(pair, "MATCH (a:User)-[r]->(b) WITH a, [b, r] AS l DELETE l[COUNT { (a)-->() } - 1]").let { (given, left) -> "$given leaving $left" },
            "A node is deleted that still has relationships",
        )
        // A plain DELETE: worked out again, the index tested c for relationships, and failed for c's; Neo4j deletes r and b.
        val related = listOf("CREATE (:A)-[:R]->(:B), (:C)-[:S]->(:D)")
        assertEquals(
            "[] leaving [[3,1]]",
            deleting(related, "MATCH (:A)-[r:R]->(b:B), (c:C) WITH r, b, [c, b] AS l DELETE r, l[COUNT { (b)--() }]").let { (given, left) -> "$given leaving $left" },
        )
        // And one that deleted b with r, where Neo4j deletes r alone.
        assertEquals(
            "[] leaving [[4,1]]",
            deleting(related, "MATCH (:A)-[r:R]->(b:B) WITH b, [r, b] AS l DELETE l[COUNT { (b)--() } - 1]").let { (given, left) -> "$given leaving $left" },
        )
    }

    @Test
    fun `writes yaml's cases of a DELETE of an expression, of head() and the like, of one a clock picks, of one whose index reads the graph and of a path give the spec's rows on SQLite`() {
        val json = ObjectMapper()
        for (name in listOf("DELETE of an expression", "DELETE of head(), last(), coalesce(), startNode(), endNode() or a CASE", "DELETE of a list's item picked by a clock", "DELETE of an expression whose index reads the graph", "DELETE of a path")) SqliteStore().use { store ->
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
