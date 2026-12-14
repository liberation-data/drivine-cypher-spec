package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#609: in a statement that writes, a test of a kind only the row tells, of a side worked out
 * of an aggregate (`collect(n.vs)[0].a`), is read as the row is worked out, after grouping, as #606's are (`afterAggregate`): the
 * guard of the rows read before grouping read the aggregate where SQL allows none, and the store refused the statement (misuse
 * of aggregate) whether the value was of a kind taken or not: SQLite, which writes the aggregate into the expression itself. A key,
 * a number index, an index the row tells, a float index given, a truth value or a temporal value beside a number, and a condition.
 * This runs them on SQLite in memory.
 */
class AggregateKindGuardTest {
    private val seed = "CREATE (:T {vs: 'a', vn: 3, i: 1, vb: true, ls: ['a', 'b'], li: [1, 2], d: date('2020-01-02'), du: duration('P1D'), z: 'kept'})"
    private val left = "MATCH (n:T) RETURN [n.vs, n.z]"
    private val kept = """[["a","kept"]]"""

    /** Each place an expression [e] is worked out of the rows grouped, in a statement that writes. */
    private fun shapes(e: String) = listOf(
        "MATCH (n:T) WITH $e AS x CREATE (:R {x: x}) RETURN x",
        "MATCH (n:T) SET n.z = 'w' RETURN $e AS x",
        "MATCH (n:T) WITH $e AS x MATCH (m:T) SET m.z = x RETURN m.z",
    )

    private fun written(cypher: String): Pair<String, String> = SqliteStore().use { store ->
        store.run(seed)
        store.run(cypher, mapOf("f" to 1.5)) to store.run(left).replace(" ", "")
    }

    @Test
    fun `a side of a kind taken, worked out of an aggregate, writes`() {
        for ((e, x) in listOf(
            "collect(n.d)[0].year" to "2020",
            "collect(n.li)[0][0]" to "1", "max(n.ls)[0]" to "\"a\"", // kindTested of a number index
            "collect(n.li)[0][collect(n.i)[0]]" to "2", // kindTested of an index the row tells
            "coalesce(collect(n.missing)[0][\$f], 0)" to "0", // floatGiven
            "collect(n.vn)[0] + 1" to "4", "collect(n.vn)[0] - 1" to "2", // temporalRefused: a truth value, and an undefined one
            "CASE WHEN collect(n.vb)[0] THEN 1 ELSE 2 END" to "1", "NOT collect(n.vb)[0]" to "false", // bool
            "collect(n.vb)[0] AND collect(n.vb)[0]" to "true", "collect(n.vb)[0] XOR collect(n.vb)[0]" to "false", // bool
            "collect(n.vb)[0] OR false" to "true",
            "collect({a: n.vs})[0]['a']" to "\"a\"", // keyTested via ['a']
            "collect({a: n.vs})[0].a" to "\"a\"", // keyTested via .a
            "(collect(n.du)[0] * collect(n.vn)[0]).days" to "3",
        )) for (cypher in shapes(e)) {
            assertEquals("[$x]", written(cypher).first.replace(" ", ""), cypher)
        }
    }

    @Test
    fun `a side of a kind not taken, worked out of an aggregate, fails as it runs, naming it, and writes nothing`() {
        for ((e, failure) in listOf(
            "collect(n.vs)[0].a" to "not a key of a text", // keyTested via .a
            "collect(n.vs)[0]['a']" to "not a key of a text", // keyTested via ['a']
            "collect(n.vs)[0][0]" to "not a text by a number", // kindTested of a number index
            "collect(n.li)[0][\$f]" to "not a list by a float", // floatGiven
            "collect(n.vs)[0][collect(n.i)[0]]" to "not a text by a number", // kindTested of an index the row tells
            // temporalRefused: a truth value beside a number
            "collect(n.vb)[0] + 1" to "Arithmetic of a truth value and a number fails", "collect(n.vb)[0] * 2" to "Arithmetic of a truth value and a number fails",
            "collect(n.d)[0] - 1" to "", "collect(n.d)[0] + collect(n.d)[0]" to "date and date", // temporalRefused: an undefined one
            "CASE WHEN collect(n.vn)[0] THEN 1 ELSE 2 END" to "not a number", "NOT collect(n.vn)[0]" to "not a number", // bool
            "collect(n.vs)[0] AND collect(n.vb)[0]" to "not a text", "collect(n.vs)[0] OR collect(n.vb)[0]" to "not a text", // bool
            "collect(n.vb)[0] XOR collect(n.vs)[0]" to "not a text", // bool
        )) for (cypher in shapes(e)) {
            val (gave, left) = written(cypher)
            assertTrue(gave.startsWith("fails: ") && "misuse of aggregate" !in gave && failure in gave, "$cypher: $gave")
            assertEquals(kept, left, cypher)
        }
    }

    @Test
    fun `Postgres and Oracle compile each, the aggregate worked out in a query of its own that a gathered test reads after grouping`() {
        // SQLite wrote json_group_array() into the expression itself, so a test gathered of it read the aggregate before grouping.
        // Postgres and Oracle work collect() out in a query of its own, whose column a test gathered, or one read as the row is
        // worked out, reads: either runs. No test here runs them.
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) for (e in listOf(
            "collect(n.vs)[0].a", "collect(n.vs)[0][0]", "collect(n.li)[0][collect(n.i)[0]]", "collect(n.li)[0][\$f]",
            "collect(n.vb)[0] + 1", "collect(n.d)[0] - 1", "NOT collect(n.vn)[0]",
        )) for (cypher in shapes(e)) {
            val sql = compiler.compile(cypher, mapOf("f" to 1.5)).sql
            assertTrue(sql.isNotEmpty(), "${compiler::class.simpleName} $cypher")
        }
    }
}
