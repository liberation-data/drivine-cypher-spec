package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#163, its first two stages: a path is compared by its nodes and its relationships in order,
 * and is held within a value the statement builds, a list collect() or a pattern comprehension gives or one written, as a token of
 * its ids, `{"$p": {"n": [...], "e": [...]}}`, which length(), nodes(), relationships() and a DELETE read, and which no value a
 * caller is given holds: returning one is refused as returning a path is. The spec's cases of it, run here on SQLite in memory.
 */
class PathHeldSqliteTest {

    private val json = ObjectMapper()
    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    @Test
    fun `the spec's cases of a path a list holds give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf("A path a list holds", "Returning a path")
        val spec = CypherSpec.load("queries.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        SqliteStore().use { store ->
            val before = { store.run("MATCH (n) DETACH DELETE n"); store.run(spec.graph!!); Unit }
            spec.tests("sqlite", before) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
        }
        assertTrue(steps >= 30, "$steps")
    }

    @Test
    fun `the spec's cases of paths compared, deleted from a list and held through a write give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf("A path equal to one walked the other way", "DELETE of a path a list or a map holds", "A path a list holds, through a write")
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        spec.cases.forEach { case ->
            SqliteStore().use { store ->
                spec.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            }
        }
    }

    @Test
    fun `a value that may hold a path is given to no caller, typed or not, through every form that builds it`() {
        val forms = listOf(
            "collect(p)", "[p]", "{a: p}", "[[p]]", "head(collect(p))", "collect(p)[0]", "[x IN collect(p) | x]", "[x IN collect(p) | [x]]",
            "coalesce(p, p)", "CASE WHEN true THEN p END", "reduce(a = [], x IN [p] | a + [x])", "[q = ()-->() | q]", "collect(p) + [1]",
            // A path a pattern comprehension in reduce()'s step makes, which no variable outside the step names, at any depth there.
            "reduce(a = [], x IN [1] | a + [q = ()-->() | q])", "reduce(a = [], x IN [1] | a + [y IN [1] | [q = ()-->() | q]])",
            "reduce(a = {}, x IN [1] | {k: [q = ()-->() | q]})",
        )
        forms.forEach { form ->
            val cypher = "MATCH p = ()-->() RETURN $form AS x"
            compilers.forEach { compiler ->
                listOf(false, true).forEach { typed ->
                    val refused = assertFailsWith<CompilerException>("$cypher, typed $typed") { compiler.compile(cypher, emptyMap(), typed) }
                    assertEquals("A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).", refused.message, cypher)
                }
            }
        }
    }

    @Test
    fun `length(), nodes() and relationships() of an item that is no path fail as the row reads it, naming the function and the kind`() {
        SqliteStore().use { store ->
            store.run("CREATE (:A {n: 1})-[:T]->(:B)")
            assertContains(store.run("MATCH p = ()-[:T]->() RETURN [x IN [p, 1] | length(x)]"), "length() takes a path, as in Neo4j, not a")
            assertContains(store.run("MATCH p = (n)-[:T]->() RETURN [x IN [p, n] | nodes(x)]"), "nodes() takes a path, as in Neo4j, not a node")
            assertContains(store.run("MATCH p = ()-[r:T]->() RETURN [x IN [p, r] | relationships(x)]"), "relationships() takes a path, as in Neo4j, not a relationship")
            assertEquals("[[1,null]]", store.run("MATCH p = ()-[:T]->() RETURN [x IN [p, null] | length(x)]"))
            // isEmpty() takes a list, a map or a text: a path's token is a map, which it fails, as Neo4j fails isEmpty() of a path.
            assertContains(store.run("MATCH p = ()-[:T]->() RETURN [x IN [[], p] | isEmpty(x)]"), "isEmpty() takes a list, a map or a text, as in Neo4j, not a path")
            assertEquals("[[true,false,null]]", store.run("MATCH p = ()-[:T]->() WITH collect(p) AS ps RETURN [x IN [[], ps, null] | isEmpty(x)]"))
            // A path reduce()'s step makes in a pattern comprehension is held by its token, and read as the path.
            assertEquals("[[1]]", store.run("MATCH (a:A) RETURN [x IN reduce(acc = [], y IN [1] | acc + [q = (a)-[:T]->() | q]) | length(x)]"))
        }
    }

    @Test
    fun `a user's map of a key spelt as a path's token's is no path`() {
        // A user's key that begins with `$` is held with another `$` before it, so no map a user writes is read as a path.
        SqliteStore().use { store ->
            store.run("CREATE (:A)-[:T]->(:B)")
            val l = "MATCH p = ()-[:T]->() WITH [p, {`\$p`: {n: [1], e: []}}] AS l"
            assertContains(store.run("$l RETURN [x IN l | length(x)]"), "length() takes a path, as in Neo4j, not a map")
            assertEquals("[[1]]", store.run("$l RETURN [y IN l[1] | 1]"))
        }
    }

    @Test
    fun `an item that may be a path's token, iterated in comprehensions one within another, is read once at each`() {
        // Each comprehension reads its list as a list of the path alone where it is one: the list read once, the SQL as long as
        // one more level adds, where it was written out three times at each level.
        val nested = listOf("l[0]", "[w IN l[0] | w][0]", "[v IN [w IN l[0] | w][0] | v][0]", "[u IN [v IN [w IN l[0] | w][0] | v][0] | u][0]")
        val reduced = nested.map { "reduce(a = 0, y IN $it | a + length(y))" }
        listOf(nested.map { "[y IN $it | length(y)]" } to "[[1]]", reduced to "[1]").forEach { (forms, rows) ->
            compilers.forEach { compiler ->
                val sizes = forms.map { compiler.compile("MATCH p = ()-[:T]->() WITH [p, 1] AS l RETURN $it AS x").sql.length }
                val steps = sizes.zipWithNext { a, b -> b - a }
                assertTrue(steps.last() <= steps.first() * 2, "${compiler::class.simpleName}: $sizes")
            }
            SqliteStore().use { store ->
                store.run("CREATE (:A)-[:T]->(:B)")
                assertEquals(rows, store.run("MATCH p = ()-[:T]->() WITH [p, 1] AS l RETURN ${forms.last()}"))
            }
        }
    }

    @Test
    fun `a statement that holds no path compiles as before`() {
        // The path's token is written only where a path is held: a node's or a relationship's alone reads no `$p`.
        listOf(
            "MATCH (n) RETURN [x IN collect(n) | x.name]", "MATCH (n)-[r]->() WITH collect(r) AS rs DELETE rs[0]",
            "MATCH (n) WITH [n, 1] AS l RETURN [x IN l | toInteger(x)]", "MATCH (n) WITH collect(n) AS ns UNWIND ns AS x RETURN x ORDER BY x",
            "MATCH (n) RETURN reduce(a = [], x IN [n] | a + [x])",
        ).forEach { cypher -> compilers.forEach { compiler -> assertTrue("\$p" !in compiler.compile(cypher).sql, "$cypher: ${compiler.compile(cypher).sql}") } }
    }
}
