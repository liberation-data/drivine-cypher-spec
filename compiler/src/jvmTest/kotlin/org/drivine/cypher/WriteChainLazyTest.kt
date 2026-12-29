package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#1013: in a statement that writes, each value a gathered test of a kind reads is bound by a
 * query of its own, which the test of the value made of it reads by name, but a `CASE` and a `coalesce()` are lazy, as in Neo4j:
 * a branch the row doesn't take, and an argument of `coalesce()` after one that isn't null, is never worked out, in the test as
 * in the value written. Each branch here is a `round()` by a precision read from the row of a value that fails as the row reads
 * it, `toUpper()` of an item that is a node (#932), nested so that each level's test reads the one below it by name: the one the
 * row reaches fails, before anything is written, and the one it doesn't never does, on SQLite, where it runs.
 */
class WriteChainLazyTest {

    /** `round()` by `n.k` of `toFloat(size(…))` of [x], [depth] times, each level's test of its precision reading the level below it. */
    private fun nested(x: String, depth: Int = 3): String = (1 until depth).fold("round(toFloat(size($x)), n.k)") { e, _ -> "round(toFloat(size(toString($e))), n.k)" }

    private val node = "toUpper([n, 'x'][0])"
    private val case = "MATCH (n:T) SET n.r = round(CASE WHEN n.c THEN ${nested(node)} ELSE ${nested("n.s")} END, n.k) RETURN n.r AS r"
    private val coalesce = "MATCH (n:T) SET n.r = round(coalesce(${nested("n.t")}, ${nested(node)}), n.k) RETURN n.r AS r"

    private fun given(node: String, statement: String): String = SqliteStore().use { store ->
        store.rows("CREATE (:T $node)")
        store.run(statement).let { it + " " + store.run("MATCH (n:T) RETURN n.r AS r") }
    }

    @Test
    fun `a CASE's branch the row doesn't take never fails, though its test is bound by its own query`() {
        assertEquals("[3.0] [3.0]", given("{c: false, s: 'abc', k: 1}", case))
        // The branch the row takes fails, as Neo4j fails it, and writes nothing.
        given("{c: true, s: 'abc', k: 1}", case).let { assertTrue(it.startsWith("fails: ") && "toUpper() takes a text, not a node" in it && it.endsWith(" [null]"), it) }
        // A test of a kind in the branch taken fails, before anything is written.
        given("{c: false, s: 'abc', k: 'x'}", case).let { assertTrue(it.startsWith("fails: ") && it.endsWith(" [null]"), it) }
    }

    @Test
    fun `an argument of coalesce() after one that isn't null never fails, though its test is bound by its own query`() {
        assertEquals("[3.0] [3.0]", given("{t: 'abc', k: 1}", coalesce))
        // Reached where the one before it is null, it fails, as Neo4j fails it, and writes nothing.
        given("{k: 1}", coalesce).let { assertTrue(it.startsWith("fails: ") && "toUpper() takes a text, not a node" in it && it.endsWith(" [null]"), it) }
    }

    @Test
    fun `each store's test reads each level once`() {
        // Each level's test read the level below it whole, as before #1013: the statement grew with the square of its depth.
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            listOf("n.s", node).forEach { x ->
                val lengths = (2..5).map { depth -> compiler.compile("MATCH (n:T) SET n.r = round(CASE WHEN n.c THEN ${nested(x, depth)} END, n.k)").sql.length }
                val increments = lengths.zipWithNext { a, b -> b - a }
                assertTrue(increments.last() < increments.first() * 3 / 2 + 200, "${compiler::class.simpleName}: $x: $lengths")
            }
        }
    }
}
