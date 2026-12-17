package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, `^` is worked out in `BINARY_DOUBLE`, as Java's `Math.pow` works it out, of each side read as a double: past a
 * double's range an infinity, within its least 0.0, NaN for a negative number to a fraction, and an infinity for 0 to a
 * negative power. `POWER` of two `NUMBER`s, cast after, failed each with ORA-01426 or ORA-01428 (#805, #810). What each
 * statement gives is the spec's, in queries.yaml's "Float arithmetic as the statement runs": this pins the form it compiles to.
 */
class OraclePowerInDoublesTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = OracleCypherCompiler("g").compile(cypher, parameters).sql

    /** Each side of a `POWER` read as a `BINARY_DOUBLE` by its JSON type, a double as it is and a `NUMBER` made one. */
    private val inDoubles = Regex(
        """JSON_SCALAR\(POWER\(CASE JSON_VALUE\([^\n]*?\) WHEN 'double' THEN JSON_VALUE\([^\n]*? RETURNING BINARY_DOUBLE\) """ +
            """WHEN 'float' THEN JSON_VALUE\([^\n]*? RETURNING BINARY_DOUBLE\) ELSE TO_BINARY_DOUBLE\([^\n]*?\) END, CASE JSON_VALUE\([^\n]*?\) """ +
            """WHEN 'double' THEN JSON_VALUE\([^\n]*? RETURNING BINARY_DOUBLE\) WHEN 'float' THEN JSON_VALUE\([^\n]*? RETURNING BINARY_DOUBLE\) ELSE TO_BINARY_DOUBLE\(""",
    )

    private val statements = listOf(
        "UNWIND [10.0] AS x RETURN [x ^ 400, x ^ -400, x ^ 0.5, x ^ 308, x ^ 309, x ^ -323, x ^ -324]" to emptyMap(),
        "UNWIND [10] AS x RETURN [x ^ 400, x ^ -400, x ^ 2, 2 ^ 1023, 2 ^ 1024, 2 ^ -1074, 2 ^ -1075]" to emptyMap(),
        "UNWIND [0.0] AS x RETURN [x ^ -1, x ^ 0, x ^ 0.0, x ^ -0.5, (-x) ^ -1]" to emptyMap(),
        "UNWIND [-8.0] AS x RETURN [x ^ (1.0/3), x ^ 0.5, x ^ 3, x ^ -3, x ^ 401, x ^ 400]" to emptyMap(),
        "CREATE (:P {f: 10.0, i: 10, e: 400, h: 0.5}) WITH 1 AS one MATCH (n:P) RETURN [n.f ^ n.e, n.i ^ n.e, n.f ^ -n.e, n.i ^ n.h, n.f ^ n.f]" to emptyMap(),
        "RETURN [\$f ^ 400, \$i ^ 400, 10 ^ \$f]" to mapOf("f" to 10.0, "i" to 10L),
        "RETURN [10.0 ^ 400, 10 ^ 400, 1e308 ^ 2, 1.5 ^ 2000, 0.5 ^ 2000]" to emptyMap(),
        "UNWIND [10.0] AS x RETURN [x ^ 400 - x ^ 400, x ^ 400 * 0, toString(x ^ 400), x ^ 400 > 1e308]" to emptyMap(),
        "MATCH (n:A) RETURN n.x ^ n.y" to emptyMap(),
        // Compared, sorted by, summed, chosen by a CASE, and in a list's items, a reduce's and a statement that writes.
        "UNWIND [10.0] AS x WITH x WHERE x ^ 400 > 1e308 RETURN x" to emptyMap(),
        "UNWIND [10.0, 2.0] AS x RETURN x ORDER BY x ^ 400" to emptyMap(),
        "UNWIND [10.0] AS x RETURN sum(x ^ 400)" to emptyMap(),
        "UNWIND [10.0] AS x RETURN CASE WHEN x > 0 THEN x ^ 400 END" to emptyMap(),
        "UNWIND [10.0] AS x RETURN [y IN [x, 2.0] | y ^ 400]" to emptyMap(),
        "UNWIND [10.0] AS x RETURN reduce(a = 1.0, y IN [x] | a * y ^ 400)" to emptyMap(),
        "MATCH (n:A) SET n.p = n.x ^ n.y" to emptyMap(),
    )

    @Test
    fun `each power is worked out in BINARY_DOUBLE, never as POWER of two NUMBERs`() {
        statements.forEach { (cypher, parameters) ->
            val sql = sql(cypher, parameters)
            assertTrue(inDoubles.containsMatchIn(sql), "$cypher:\n$sql")
            // The NUMBER form, POWER of the two NUMBERs then cast, overflowed before the cast (ORA-01426).
            assertFalse("TO_BINARY_DOUBLE(power(" in sql, "$cypher:\n$sql")
            assertFalse(Regex("""\bpower\(""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `a power of integers is worked out in doubles too, as it is always a float`() {
        val sql = sql("UNWIND [10] AS x RETURN x ^ 400")
        assertTrue(inDoubles.containsMatchIn(sql), sql)
        assertTrue(sql.contains("JSON_SCALAR(POWER("), sql)
    }

    @Test
    fun `NaN and the infinities given or read are still Java's pow, each side read as a double`() {
        // #647's CASE stays around it: POWER of doubles gives -∞ for -∞ ^ ∞, and +∞ for -∞ to 2^53 - 1, an odd number.
        val sql = sql("MATCH (n:A) RETURN n.x ^ n.y")
        assertTrue("'Nan', 'NaN', 'Inf', 'Infinity'" in sql && inDoubles.containsMatchIn(sql), sql)
        // A NUMBER reads 1e-200 as 0, so NaN or an infinity to it was 1.0, where Java's pow gives NaN, an infinity or 0 (#810).
        assertTrue("'\$.y' RETURNING NUMBER) END) END AS " in sql, sql)
        assertFalse("'\$.y' RETURNING NUMBER) END AS " in sql, sql)
    }
}
