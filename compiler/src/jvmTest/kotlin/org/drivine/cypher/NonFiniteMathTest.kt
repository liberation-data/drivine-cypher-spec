package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.NonFiniteResults
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#628: `floor()`, `ceil()` and the functions of a number give for NaN and the infinities
 * what Java's `Math` gives, as Neo4j does, where SQLite gave null for NaN. What each store gives is the spec's (queries.yaml,
 * "NaN and the infinities as parameters"; writes.yaml, "NaN worked out from stored infinities"): this is SQLite's `floor()`
 * and `ceil()`, run (the module's store registers no `drivine_math`), the table the compiler writes the answers from, and
 * the statements the change leaves as they were.
 */
class NonFiniteMathTest {

    private val nan = """{"${'$'}numberDouble":"NaN"}"""

    private fun run(cypher: String, parameters: Map<String, Any?> = emptyMap()) = SqliteStore().use { it.run(cypher, parameters) }

    @Test
    fun `floor() and ceil() keep NaN worked out and given, and the infinities`() {
        assertEquals("[[$nan,$nan]]", run("UNWIND [0.0] AS a WITH a / a AS x RETURN [floor(x), ceil(x)]"))
        assertEquals(
            "[[$nan,$nan,9e999,-9e999,-9e999]]",
            run("RETURN [floor(\$p), ceil(\$p), ceil(\$i), floor(\$n), ceil(\$n)]", mapOf("p" to Double.NaN, "i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY)),
        )
    }

    @Test
    fun `floor() and ceil() of finite numbers and null are as before`() {
        assertEquals("[[-3.0,-2.0,2.0,3.0,null,null]]", run("UNWIND [0.0] AS a WITH a / a AS x RETURN [floor(-2.5), ceil(-2.5), floor(2.5), ceil(2.5), floor(null), ceil(null)]"))
    }

    @Test
    fun `in a statement that writes, floor() of NaN worked out from stored infinities is NaN, and of one stored the infinity`() {
        SqliteStore().use { store ->
            store.run("CREATE (:W {b: \$i, c: [\$n]})", mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY))
            assertEquals(
                "[[\"NaN\",9e999,-9e999]]",
                store.run("MATCH (n:W) WITH n, n.b + n.c[0] AS x SET n.f = toString(floor(x)) RETURN [n.f, ceil(n.b), floor(n.c[0])]"),
            )
        }
    }

    @Test
    fun `the answers for NaN and the infinities are Java's Math's`() {
        val java = mapOf<String, (Double) -> Double>(
            "floor" to Math::floor, "ceil" to Math::ceil, "exp" to Math::exp, "log" to Math::log, "log10" to Math::log10,
            "sqrt" to Math::sqrt, "sin" to Math::sin, "cos" to Math::cos, "tan" to Math::tan, "cot" to { 1.0 / Math.tan(it) },
            "asin" to Math::asin, "acos" to Math::acos, "atan" to Math::atan, "degrees" to Math::toDegrees,
            "radians" to Math::toRadians, "haversin" to { (1.0 - Math.cos(it)) / 2.0 },
        )
        assertEquals(java.keys, NonFiniteResults.OF.keys)
        for ((name, results) in NonFiniteResults.OF) {
            val f = java.getValue(name)
            assertEquals(
                listOf(f(Double.NaN), f(Double.POSITIVE_INFINITY), f(Double.NEGATIVE_INFINITY)),
                listOf(results.nan, results.infinity, results.negativeInfinity),
                name,
            )
        }
    }

    @Test
    fun `the angles atan2() gives where one number is an infinity are Java's Math's`() {
        val sql = OracleCypherCompiler("g").compile("MATCH (n:A) RETURN atan2(n.x, n.y)").sql
        val infinities = listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)
        val pairs = infinities.flatMap { a -> listOf(a to 1.0, a to -1.0, 1.0 to a, -1.0 to a, a to Double.POSITIVE_INFINITY, a to Double.NEGATIVE_INFINITY) }
        for ((y, x) in pairs) assertTrue("TO_BINARY_DOUBLE('${Math.atan2(y, x)}')" in sql, "atan2($y, $x) = ${Math.atan2(y, x)}")
    }

    @Test
    fun `Postgres compiles no test of NaN or an infinity where the statement is given and works out none`() {
        val postgres = PostgresCypherCompiler("g")
        assertFalse("'Infinity'" in postgres.compile("MATCH (n:A) RETURN [floor(n.x), sqrt(n.x), atan2(n.x, n.y)]").sql)
        assertTrue("'Infinity'" in postgres.compile("RETURN [floor(\$p), sqrt(\$p), atan2(\$p, 1)]", mapOf("p" to Double.NaN)).sql)
    }

    @Test
    fun `SQLite tests for NaN only where the statement is given or works out one, and for an infinity, which it stores, always`() {
        val sqlite = SqliteCypherCompiler("g").compile("MATCH (n:A) RETURN [floor(n.x), exp(n.x), atan(n.x)]").sql
        // The test of NaN reads the key it is held by; the float it is made is written only where that test is.
        assertFalse("'\$.\"\$numberDouble\"'" in sqlite, sqlite)
        assertTrue("'Infinity'" in sqlite, sqlite)
        // sqrt(-Infinity) and sin(Infinity) are NaN, so a statement that takes one of a stored value works NaN out.
        for (cypher in listOf("MATCH (n:A) RETURN sqrt(n.x)", "MATCH (n:A) RETURN sin(n.x) = sin(n.x)")) {
            val compiled = SqliteCypherCompiler("g").compile(cypher)
            assertTrue(compiled.nonFinite && "'\$.\"\$numberDouble\"'" in compiled.sql, compiled.sql)
        }
    }

    @Test
    fun `Oracle tests a double for NaN and the infinities by its text, and writes them as its own constants`() {
        val sql = OracleCypherCompiler("g").compile("MATCH (n:A) RETURN [floor(n.x), exp(n.x), atan2(n.x, n.y)]").sql
        assertTrue("'Nan', 'NaN', 'Inf', 'Infinity', '-Inf', '-Infinity'" in sql, sql)
        assertTrue("JSON_SCALAR(BINARY_DOUBLE_NAN)" in sql && "JSON_SCALAR(-BINARY_DOUBLE_INFINITY)" in sql, sql)
        assertFalse("TO_BINARY_DOUBLE('NaN')" in sql || "TO_BINARY_DOUBLE('Infinity')" in sql, sql)
    }
}
