package org.drivine.cypher

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#647: `^` of NaN or an infinity is what Java's `Math.pow` gives, as Neo4j does, where SQLite
 * gave 1.0 for `1 ^ ∞` and null for a power of NaN. What each store gives is the spec's (queries.yaml, "NaN and the infinities
 * as parameters"; writes.yaml, "NaN worked out from stored infinities"): this is SQLite's, run over every pair of a few bases and
 * exponents one of which is NaN or an infinity, against Java's.
 */
class NonFinitePowerTest {

    private val nan = """{"${'$'}numberDouble":"NaN"}"""

    private fun run(cypher: String, parameters: Map<String, Any?> = emptyMap()) = SqliteStore().use { it.run(cypher, parameters) }

    /** A float as SQLite's rows give it: NaN as its tag, an infinity as a real past any double. */
    private fun double(node: JsonNode): Double =
        if (node.isObject) node["\$numberDouble"]!!.asText().toDouble() else node.asText().toDouble()

    @Test
    fun `each power of NaN or an infinity is Java's`() {
        val values = listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, 1.0, -1.0, 2.0, -2.0, 0.5, -0.5, 3.0, -3.0, 2.5, -2.5)
        val pairs = values.flatMap { x -> values.map { y -> listOf(x, y) } }.filter { (x, y) -> !x.isFinite() || !y.isFinite() }
        val rows = CypherJson.readTree(run("UNWIND \$pairs AS p RETURN [p[0], p[1], p[0] ^ p[1]]", mapOf("pairs" to pairs)))
        assertEquals(pairs.size, rows.size())
        for (row in rows) {
            val (x, y, power) = row.map { double(it) }
            // SQLite's JSON holds no negative zero: -0.0 is 0.0 there, as on the other SQL stores.
            fun unsigned(d: Double) = if (d == 0.0) 0.0 else d
            assertEquals(unsigned(Math.pow(x, y)), unsigned(power), "$x ^ $y")
        }
    }

    @Test
    fun `a power of a stored infinity is Java's, and NaN made so is equal to nothing`() {
        SqliteStore().use { store ->
            store.run("CREATE (:W {b: \$i, c: [\$n]})", mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY))
            assertEquals(
                "[[$nan,$nan,1.0,0.0,9e999,-9e999,false]]",
                store.run("MATCH (n:W) RETURN [1 ^ n.b, (-1) ^ n.c[0], n.b ^ 0, 2 ^ n.c[0], n.b ^ 2, n.c[0] ^ 3, (1 ^ n.b) = (1 ^ n.b)]"),
            )
        }
    }

    @Test
    fun `a write of NaN worked out by a power of a stored infinity is refused, and of an infinity stored`() {
        SqliteStore().use { store ->
            store.run("CREATE (:W {b: \$i})", mapOf("i" to Double.POSITIVE_INFINITY))
            // SQLite's JSON holds no NaN, so a SET of it fails as it runs, rather than store another value.
            assertTrue("works out NaN" in store.run("MATCH (n:W) SET n.y = 1 ^ n.b"))
            assertEquals("[[null,9e999]]", store.run("MATCH (n:W) SET n.z = n.b ^ 2 RETURN [n.y, n.z]"))
        }
    }

    @Test
    fun `an infinity to a whole number past 2^53 is to an even one, as the double it is read as`() {
        // 2^53 + 1, odd as an integer, is 2^53 as a double, as Java's pow reads it: so -∞ to it is +∞, as to any double past 2^53.
        assertEquals(
            "[[9e999,9e999,9e999,-9e999,-9e999,0.0]]",
            run(
                "RETURN [\$m ^ 9007199254740993, \$m ^ \$p, \$m ^ 1e300, \$m ^ 9007199254740991, \$m ^ 3, \$m ^ \$q]",
                mapOf("m" to Double.NEGATIVE_INFINITY, "p" to 9007199254740993L, "q" to Long.MIN_VALUE),
            ),
        )
    }

    @Test
    fun `the least integer and the greatest to an infinity are Java's`() {
        // ABS() of -2^63 overflows on SQLite: the base is compared with 1 and -1 instead.
        assertEquals(
            "[[9e999,0.0,9e999,0.0,$nan]]",
            run(
                "RETURN [\$l ^ \$i, \$l ^ \$n, \$g ^ \$i, \$g ^ \$n, \$o ^ \$i]",
                mapOf("l" to Long.MIN_VALUE, "g" to Long.MAX_VALUE, "o" to -1L, "i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY),
            ),
        )
    }

    @Test
    fun `a power of finite numbers and of null is as before`() {
        assertEquals("[[8.0,0.25,1.0,null,null,null]]", run("RETURN [2 ^ 3, 2 ^ -2, 5 ^ 0, 2 ^ null, null ^ 2, \$i ^ null]", mapOf("i" to Double.POSITIVE_INFINITY)))
    }

    @Test
    fun `Postgres tests for none where the statement is given and works out none, and Oracle always`() {
        assertFalse("'Infinity'" in PostgresCypherCompiler("g").compile("MATCH (n:A) RETURN n.x ^ n.y").sql)
        assertTrue("'Infinity'" in PostgresCypherCompiler("g").compile("RETURN \$p ^ 2", mapOf("p" to Double.NaN)).sql)
        assertTrue("'Nan', 'NaN', 'Inf', 'Infinity'" in OracleCypherCompiler("g").compile("MATCH (n:A) RETURN n.x ^ n.y").sql)
    }
}
