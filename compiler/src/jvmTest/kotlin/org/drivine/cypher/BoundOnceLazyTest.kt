package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#1013: a function's argument that it reads more than once is bound once, at its call, but a
 * `CASE` and a `coalesce()` are lazy, as in Neo4j: a branch the row doesn't take, and an argument of `coalesce()` after one that
 * isn't null, is never worked out, so a value there that would fail fails nothing. Each branch and argument here is a function
 * nested so that its argument is bound at the call, `isNaN(toInteger(…))`, whose innermost `isNaN()` fails a text in what a read
 * returns (#1010): the one the row reaches fails, and the one it doesn't never does, on SQLite, where it runs.
 */
class BoundOnceLazyTest {

    /** `isNaN()` of `toInteger()` of [x], [depth] times, each level's argument long enough to be bound once at its call. */
    private fun nested(x: String, depth: Int = 3): String = (1 until depth).fold("isNaN($x)") { e, _ -> "isNaN(toInteger($e))" }

    private val case = "MATCH (n:T) RETURN CASE WHEN n.c THEN ${nested("n.x")} ELSE ${nested("n.y")} END AS r"
    private val coalesce = "MATCH (n:T) RETURN coalesce(toInteger(${nested("n.x")}), toInteger(${nested("n.y")})) AS r"

    private fun given(node: String, statement: String): String = SqliteStore().use { store ->
        store.rows("CREATE (:T $node)")
        store.run(statement)
    }

    @Test
    fun `a CASE's branch the row doesn't take never fails, though each branch's argument is bound at its call`() {
        assertEquals("[false]", given("{c: true, x: 1.5, y: 'bad'}", case))
        assertEquals("[false]", given("{c: false, x: 'bad', y: 2.5}", case))
        // The branch the row takes fails, as Neo4j fails it.
        assertTrue(given("{c: true, x: 'bad', y: 2.5}", case).let { it.startsWith("fails: ") && "isNaN() takes a number, not a text" in it }, given("{c: true, x: 'bad', y: 2.5}", case))
        assertTrue(given("{c: false, x: 1.5, y: 'bad'}", case).let { it.startsWith("fails: ") && "isNaN() takes a number, not a text" in it })
    }

    @Test
    fun `an argument of coalesce() after one that isn't null never fails, though each is bound at its call`() {
        assertEquals("[0]", given("{x: 1.5, y: 'bad'}", coalesce))
        // Reached where the one before it is null, it fails, as Neo4j fails it.
        assertTrue(given("{y: 'bad'}", coalesce).let { it.startsWith("fails: ") && "isNaN() takes a number, not a text" in it }, given("{y: 'bad'}", coalesce))
        assertEquals("[0]", given("{y: 2.5}", coalesce))
    }

    @Test
    fun `each store writes each nested argument once`() {
        // Written out at each read, as before #1013, three levels deep each branch was 75k characters on SQLite; bound once, a few thousand.
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            listOf(case, coalesce).forEach { cypher ->
                val length = compiler.compile(cypher).sql.length
                assertTrue(length < 25_000, "${compiler::class.simpleName}: $cypher: $length")
            }
        }
    }
}
