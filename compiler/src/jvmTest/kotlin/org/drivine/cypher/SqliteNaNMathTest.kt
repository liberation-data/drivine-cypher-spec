package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#626: on SQLite, whose JSON holds NaN apart from its numbers, `abs()` and `round()`
 * of NaN are NaN and `sign()` of it is 0, as Neo4j gives them, where each gave null. What each store gives is the spec's
 * (queries.yaml, "NaN and the infinities as parameters"; writes.yaml, "NaN worked out from stored infinities"): this is
 * SQLite's, run, with the edges a precision or mode puts on a round, and the statements the change leaves as they were.
 */
class SqliteNaNMathTest {

    private val nan = """{"${'$'}numberDouble":"NaN"}"""

    private fun run(cypher: String, parameters: Map<String, Any?> = emptyMap()) = SqliteStore().use { it.run(cypher, parameters) }

    @Test
    fun `abs() and round() of NaN worked out are NaN, and sign() of it 0`() {
        assertEquals(
            "[[$nan,$nan,0,$nan,$nan,$nan,$nan,\"NaN\",\"NaN\"]]",
            run("UNWIND [0.0] AS a WITH a / a AS x RETURN [x, abs(x), sign(x), round(x), round(x, 2), round(x, 2, 'HALF_UP'), round(x, 0, 'CEILING'), toString(abs(x)), toString(round(x))]"),
        )
    }

    @Test
    fun `abs(), round() and sign() of NaN given are as of NaN worked out`() {
        assertEquals("[[$nan,0,$nan,$nan]]", run("RETURN [abs(\$n), sign(\$n), round(\$n), round(\$n, 1)]", mapOf("n" to Double.NaN)))
    }

    @Test
    fun `the infinities and finite numbers are as before`() {
        assertEquals(
            "[[9.0e+999,9.0e+999,1,9.0e+999,9.0e+999], [-9.0e+999,9.0e+999,-1,-9.0e+999,-9.0e+999]]",
            run("UNWIND [1.0, -1.0] AS a WITH toFloat(a) / 0.0 AS x RETURN [x, abs(x), sign(x), round(x), round(x, 2, 'HALF_UP')]"),
        )
        assertEquals("[[2.5,-1,-2.0,-2.0], [2.5,1,3.0,2.0]]", run("UNWIND [-2.5, 2.5] AS x RETURN [abs(x), sign(x), round(x), round(x, 0, 'HALF_DOWN')]"))
    }

    @Test
    fun `a round of NaN by a null precision or mode is null, and by a precision out of range fails, as of any number`() {
        assertEquals("[[null,null,$nan]]", run("UNWIND [0.0] AS a WITH a / a AS x RETURN [round(x, null), round(x, 2, null), round(x, 1, 'UP')]"))
        assertTrue(run("UNWIND [0.0] AS a WITH a / a AS x RETURN round(x, -1)").startsWith("fails:"))
    }

    @Test
    fun `NaN kept by abs() and sign() of it go on through arithmetic`() {
        assertEquals("[[$nan,1]]", run("UNWIND [0.0] AS a WITH a / a AS x RETURN [abs(x) + 1, sign(x) + 1]"))
    }

    @Test
    fun `abs(), round() and sign() of null stay null where the statement works out NaN`() {
        assertEquals("[[null,null,null,$nan]]", run("UNWIND [0.0] AS a WITH a / a AS x RETURN [abs(null), sign(null), round(null), abs(x)]"))
    }

    @Test
    fun `in a statement that writes, NaN worked out from stored infinities is a number, which abs(), sign() and round() take`() {
        // #607's test of a kind only the row tells, which a write runs, reads NaN, an object in SQLite's JSON, as the number it is.
        SqliteStore().use { store ->
            store.run("CREATE (:W {b: \$i, c: [\$n]})", mapOf("i" to Double.POSITIVE_INFINITY, "n" to Double.NEGATIVE_INFINITY))
            assertEquals(
                "[[\"NaN\",\"NaN\",0,0]]",
                store.run("MATCH (n:W) WITH n, n.b + n.c[0] AS x SET n.za = toString(abs(x)), n.zr = toString(round(x, 1, 'UP')), n.zs = sign(x) RETURN [n.za, n.zr, n.zs, sign(x)]"),
            )
            assertEquals("[[\"NaN\",\"NaN\",0]]", store.run("MATCH (n:W) RETURN [n.za, n.zr, n.zs]"))
        }
    }

    @Test
    fun `a statement that works out no NaN compiles no test for one, and the other stores compile none`() {
        val sqlite = SqliteCypherCompiler("g").compile("MATCH (n:A) RETURN [abs(n.x), sign(n.x), round(n.x, 2)]").sql
        assertFalse("numberDouble" in sqlite, sqlite)
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            val sql = compiler.compile("UNWIND [0.0] AS a WITH a / a AS x RETURN [abs(x), sign(x), round(x, 2)]").sql
            assertFalse("numberDouble" in sql, sql)
        }
    }

    @Test
    fun `on Oracle a double's abs(), sign() and round() read it as a BINARY_DOUBLE, NaN tested before the sign`() {
        // Oracle's half, liberation-data/drivine-cypher-spec#627: its NUMBER holds no NaN or infinity, so a double read so was null.
        val sql = OracleCypherCompiler("g").compile("MATCH (n:A) RETURN [abs(n.x), sign(n.x), round(n.x, 2)]").sql
        assertTrue("JSON_SCALAR(ABS(JSON_VALUE(" in sql, sql)
        assertTrue("SIGN(CAST(GREATEST(LEAST(NANVL(JSON_VALUE(" in sql, sql)
        // Its kind told before it is read, not by a filter in the path, which a lax path applies to each item of a list: [5] signed as 5.
        assertTrue("$.x.type()') IN ('number', 'double', 'float') THEN SIGN(CAST(" in sql, sql)
        assertFalse("?(@.type() == \"number\"" in sql, sql)
        assertTrue("IS INFINITE OR JSON_VALUE(" in sql && "RETURNING BINARY_DOUBLE) IS NAN) THEN CASE WHEN NOT (" in sql, sql)
    }
}
