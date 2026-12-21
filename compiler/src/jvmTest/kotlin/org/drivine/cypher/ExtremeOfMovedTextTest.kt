package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `toString()` of the least or greatest of values the statement works out as temporal values, `min(n.born + duration(…))`,
 * writes no list's text in case it is one, as `toString()` of such a value writes none: it is a temporal value or null. On an
 * Oracle store without its function of a list's text, that text, written out around the value's read, made Oracle plan the
 * statement for about 16 minutes each time it ran (liberation-data/drivine-cypher-spec#888). The answers are the spec's
 * (temporal.yaml, "Stored moments moved by a duration, taken least, greatest, in order and summed up").
 */
class ExtremeOfMovedTextTest {

    /** Compiled as drivine4j compiles for a store without the era functions, which leaves the store's list text uncallable too. */
    private val bare = OracleCypherCompiler("g", true, false, emptySet(), null, false, false, false, false)
    private val full = OracleCypherCompiler("g", true, false, emptySet(), null, false, false, false, true)

    private fun sql(compiler: OracleCypherCompiler, cypher: String) = compiler.compile(cypher, emptyMap()).sql

    @Test
    fun `toString of min or max of a moved value writes no list's text, as toString of the value writes none`() {
        listOf(
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x RETURN [toString(min(x)), toString(max(x))]",
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x RETURN toString(min(x))",
            "MATCH (n:N) WITH n.born + duration('P1DT2H') AS x WITH min(x) AS a, max(x) AS b RETURN [toString(a), toString(b)]",
        ).forEach { cypher ->
            // Without the store's function of a list's text, the SQL is as long as with it: no list's text is written out.
            assertEquals(sql(full, cypher).length, sql(bare, cypher).length, cypher)
        }
    }

    @Test
    fun `toString of min of a stored value still writes a list's text, as a stored value may be a list`() {
        val cypher = "MATCH (n:N) RETURN toString(min(n.born))"
        assertTrue(sql(bare, cypher).length > sql(full, cypher).length, cypher)
    }
}
