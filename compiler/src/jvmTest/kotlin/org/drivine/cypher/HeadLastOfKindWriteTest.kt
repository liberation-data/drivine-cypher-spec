package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#660: in a statement that writes, `head()` or `last()` of a text, a number, a truth value,
 * a map or a temporal value whose kind only the row tells fails the statement before it writes anything, as Neo4j fails it as
 * it runs, where a SQL store gave null, or on Postgres and Oracle the value itself, and a SET wrote it. Null is null, a list is
 * read as before, and so is any value in a statement that only reads (#453). writes.yaml pins these on each store; this runs
 * them on SQLite in memory.
 */
class HeadLastOfKindWriteTest {
    private val seed = "CREATE (:T {vs: 'a', ls: ['a', 'b'], vb: true, i: 1, f: 0.5, d: date('2020-01-02'), z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vs, n.z]"
    private val kept = """[["a","kept"]]"""

    private fun written(cypher: String): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher) to store.run(left).replace(" ", "")
    }

    private val wrongKinds = listOf("n.vs", "n.vb", "n.i", "n.f", "n.d", "properties(n)['vs']", "[n.ls, n.vs][1]", "[{a: 1}, n.vs][0]")

    @Test
    fun `head() or last() of a value that is no list, which the row tells, fails a write, which leaves the data as it was`() {
        for (f in listOf("head", "last")) for (x in wrongKinds) {
            for (cypher in listOf(
                "MATCH (n:T) SET n.z = $f($x)", "MATCH (n:T) WHERE $f($x) IS NULL DETACH DELETE n", "MATCH (n:T) CREATE (:U {x: $f($x)})",
                "MATCH (n:T) MERGE (u:U {k: 1}) ON CREATE SET u.x = $f($x)", "MATCH (n:T) UNWIND [$x] AS u SET n.z = $f(u)",
            )) {
                val (gave, left) = written(cypher)
                assertTrue(gave.startsWith("fails: ") && ("which only the row tells" in gave || "head() and last() take a list, as in Neo4j, not" in gave), "$cypher: $gave")
                assertEquals(kept, left, cypher)
            }
        }
    }

    @Test
    fun `where nothing is gathered, as in reduce(), it fails as it runs, naming the function and the kind`() {
        for (f in listOf("head", "last")) for ((items, kind) in listOf(
            "n.vs" to "text", "n.i" to "number", "n.vb" to "truth value", "{a: 1}, n.vs" to "map", "n.d" to "temporal value",
        )) {
            val (gave, left) = written("MATCH (n:T) SET n.z = reduce(s = '', x IN [$items] | $f(x))")
            assertTrue("take a list, as in Neo4j, not $f() of a $kind" in gave, "$f $items: $gave")
            assertEquals(kept, left, "$f $items")
        }
    }

    @Test
    fun `of an aggregate, which the guard of the rows read can't test, it fails as it runs, and an aggregate list is read`() {
        for ((cypher, named) in listOf("head(max(n.vs))" to "head() of a text", "last(min(n.d))" to "last() of a temporal value")) {
            val (gave, left) = written("MATCH (n:T) SET n.z = $cypher")
            assertTrue("take a list, as in Neo4j, not $named" in gave, "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
        assertEquals("[]" to """[["a","a"]]""", written("MATCH (n:T) SET n.z = head(max(n.ls))"))
        assertEquals("[]" to """[["a","a"]]""", written("MATCH (n:T) SET n.z = head(collect(n.vs))"))
    }

    @Test
    fun `a parameter, an entry of one, or a bulk write's row that is no list fails, as Neo4j fails it as it runs, and a list is read`() {
        fun given(cypher: String, parameters: Map<String, Any?>) = SqliteStore().use { store ->
            store.run(seed)
            store.run(cypher, parameters) to store.run(left).replace(" ", "")
        }
        for ((cypher, parameters) in listOf(
            "MATCH (n:T) SET n.z = head(\$s)" to mapOf("s" to "a"), "MATCH (n:T) SET n.z = last(\$s)" to mapOf("s" to 3),
            "MATCH (n:T) SET n.z = head(\$m.s)" to mapOf("m" to mapOf("s" to "a")),
            "UNWIND \$rows AS r MATCH (n:T) SET n.z = head(r.s)" to mapOf("rows" to listOf(mapOf("s" to "a"))),
        )) {
            val (gave, left) = given(cypher, parameters)
            assertTrue(gave.startsWith("fails: "), "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
        assertEquals("[]" to """[["a","q"]]""", given("MATCH (n:T) SET n.z = head(\$m.s)", mapOf("m" to mapOf("s" to listOf("q")))))
        assertEquals("[]" to """[["a","q"]]""", given("UNWIND \$rows AS r MATCH (n:T) SET n.z = last(r.s)", mapOf("rows" to listOf(mapOf("s" to listOf("q"))))))
    }

    @Test
    fun `a list, null, and any value where the statement only reads, are read as before`() {
        assertEquals("""[["a","a"]]""", SqliteStore().use { it.run(seed); it.run("MATCH (n:T) SET n.z = head(n.ls)"); it.run(left).replace(" ", "") })
        assertEquals("""[["a","b"]]""", SqliteStore().use { it.run(seed); it.run("MATCH (n:T) SET n.z = last(n.ls)"); it.run(left).replace(" ", "") })
        assertEquals("""[["a",null]]""", SqliteStore().use { it.run(seed); it.run("MATCH (n:T) SET n.z = head(n.none)"); it.run(left).replace(" ", "") })
        assertEquals("""[["a","T"]]""", SqliteStore().use { it.run(seed); it.run("MATCH (n:T) SET n.z = last(labels(n))"); it.run(left).replace(" ", "") })
        // A list the statement makes, or Neo4j types as one when it plans the statement, is tested for nothing; a value the row
        // tells is, by the write's guard, on each store.
        val guarded = "which only the row tells"
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g", null)).forEach { compiler ->
            for (cypher in listOf(
                "MATCH (n:T) SET n.z = head(['a', n.vs])", "MATCH (n:T) SET n.z = head(collect(n.vs))", "MATCH (n:T) RETURN head(n.vs)",
                "MATCH (n:T) SET n.z = head(keys(n))", "MATCH (n:T) SET n.z = last(labels(n))",
            )) {
                assertFalse(guarded in compiler.compile(cypher).sql, "${compiler::class.simpleName} $cypher")
            }
            for (f in listOf("head", "last")) assertTrue(guarded in compiler.compile("MATCH (n:T) SET n.z = $f(n.vs)").sql, "${compiler::class.simpleName} $f")
        }
    }
}
