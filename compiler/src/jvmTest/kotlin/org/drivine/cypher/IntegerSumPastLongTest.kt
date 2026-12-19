package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle and Postgres, which sum integers exactly, an integer `sum` past a long's range is a double, as on Neo4j (#339):
 * the test reads the sum the statement works out anyway.
 */
class IntegerSumPastLongTest {

    private fun value(type: String) = "JSON_VALUE(u1.item, '\$?(@.type() != \"string\")' RETURNING $type)"

    @Test
    fun `on Oracle an integer sum is summed as doubles, as floats are, where it is past a long's range`() {
        val sql = OracleCypherCompiler("g").compile("UNWIND [1, 2] AS x RETURN sum(x)").sql
        val number = value("NUMBER")
        assertTrue(
            sql.contains(
                " IS NOT NULL OR sum($number) NOT BETWEEN -9223372036854775808 AND 9223372036854775807 " +
                    "THEN JSON_SCALAR(sum(${value("BINARY_DOUBLE")})) ELSE JSON_SCALAR(COALESCE(sum($number), 0)) END"
            ),
            sql,
        )
    }

    @Test
    fun `DISTINCT sums each value once in each aggregate`() {
        val sql = OracleCypherCompiler("g").compile("UNWIND [1, 1] AS x RETURN sum(DISTINCT x)").sql
        val number = value("NUMBER")
        assertTrue(sql.contains(" OR sum(DISTINCT $number) NOT BETWEEN -9223372036854775808 AND 9223372036854775807 THEN"), sql)
        assertEquals(3, Regex("sum\\(DISTINCT ").findAll(sql).count(), sql)
        assertEquals(0, Regex("sum\\((?!DISTINCT)").findAll(sql).count(), sql)
    }

    @Test
    fun `on Postgres an integer sum past a long's range is the double of the exact sum, and SQLite's is too, worked out by halves`() {
        // #793: both sums bound once, the exact one and the doubles'; a float's written through float8's text, and integers past a
        // long's range the double of their exact sum.
        val postgres = PostgresCypherCompiler("g").compile("UNWIND [1, 2] AS x RETURN sum(x)").sql
        val number = "CASE WHEN jsonb_typeof(u1.item) = 'number' THEN CAST(u1.item #>> '{}' AS numeric) END"
        assertTrue(
            postgres.contains(
                "(SELECT CASE WHEN scale(sm.s) > 0 OR sm.s NOT BETWEEN -9223372036854775808 AND 9223372036854775807 " +
                    "THEN to_jsonb((trim_scale(CAST(CAST(CASE WHEN scale(sm.s) > 0 THEN sm.d ELSE sm.s END AS text) AS numeric)) + 0.0)) " +
                    "ELSE to_jsonb(COALESCE(sm.s, 0)) END " +
                    "FROM (SELECT sum($number) AS s, sum(CAST(round($number, 324) AS float8)) AS d) sm)"
            ),
            postgres,
        )
        val sqlite = SqliteCypherCompiler("g").compile("UNWIND [1, 2] AS x RETURN sum(x)").sql
        // drivine-cypher-spec#843: SQLite's own sum() of integers failed past the range; see SqliteSumPastLongTest.
        assertFalse(sqlite.contains("NOT BETWEEN"), sqlite)
        assertTrue(sqlite.contains(" >> 32) + (sum("), sqlite)
    }
}
