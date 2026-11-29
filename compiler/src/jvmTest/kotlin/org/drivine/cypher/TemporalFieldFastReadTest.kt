package org.drivine.cypher

import org.drivine.DrivineInternalApi
import org.drivine.cypher.sql.FragmentVariable
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A field worked out of a store's timestamp reads an ordinary stored value, of a year from 1000 on and none past the
 * microsecond, as it is, in a `WHEN` of its own before the others, on the stores that number a year BC otherwise. Without
 * it each row is cut to the microsecond and read as a year that may be BC, which made `dayOfWeek` 7.4 times as slow on
 * Postgres (0.54.0) with no answer changed, so no spec case can tell.
 */
@OptIn(DrivineInternalApi::class)
class TemporalFieldFastReadTest {

    /** The test of a tag's text that it is of a year from 1000 on, and holds no digit past the microsecond. */
    private val ordinary = "NOT BETWEEN '0' AND '9' THEN "
    private val cut = "[.][0-9]{6})[0-9]+"
    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))

    /** What each ordinary `WHEN` of [sql] reads: from its test to the next `WHEN` of the kinds. */
    private fun branches(sql: String) = sql.split(ordinary).drop(1).map { it.substringBefore(" WHEN ") }

    private fun check(where: String, sql: String, kinds: Int) {
        val branches = branches(sql)
        assertEquals(kinds, branches.size, "$where: $sql")
        for (branch in branches) {
            assertFalse(cut in branch, "$where cuts an ordinary value: $branch")
            assertFalse("g_era(" in branch || "g_held(" in branch, "$where reads an ordinary value as one that may be BC: $branch")
        }
        // The others are still cut: a real nanosecond would be rounded by the store's cast.
        assertTrue(cut in sql.substringAfterLast(ordinary), "$where: $sql")
    }

    @Test
    fun `a field of a stored value reads an ordinary one as it is, as a fragment and in a statement`() {
        val fields = mapOf("dayOfWeek" to 3, "week" to 3, "quarter" to 3, "ordinalDay" to 3, "weekYear" to 3, "epochSeconds" to 3, "epochMillis" to 3)
        for (compiler in compilers) for ((field, kinds) in fields) {
            val where = "${compiler::class.simpleName}, $field"
            check(where, compiler.value("n.at.$field", mapOf("n" to FragmentVariable.Node("n_"))).terms.single(), kinds)
            check(where, compiler.compile("MATCH (n:N) RETURN n.at.$field").sql, kinds)
        }
    }

    @Test
    fun `a stored moment moved by a duration the statement writes reads an ordinary one as it is on Postgres, and parses no duration`() {
        for (duration in listOf("P1DT2H", "P1M", "-PT0.5S")) for (sign in listOf("+", "-")) {
            val cypher = "MATCH (n:N) RETURN n.at $sign duration('$duration')"
            val sql = PostgresCypherCompiler("g").compile(cypher).sql
            // Before 1000, or past the microsecond, it is cut as before: of a date, and a local and a zoned moment, three reads.
            assertEquals(3, branches(sql).size, "$cypher: $sql")
            for (branch in branches(sql)) assertFalse(cut in branch || "g_held(" in branch, "$cypher cuts an ordinary value: $branch")
            assertFalse("regexp_match(CAST('" in sql, "$cypher parses the duration it was given as it runs: $sql")
        }
    }

    @Test
    fun `an epoch read of an ordinary value reads no nanoseconds past the microsecond`() {
        for (compiler in compilers) for (field in listOf("epochSeconds", "epochMillis")) {
            val sql = compiler.value("n.at.$field", mapOf("n" to FragmentVariable.Node("n_"))).terms.single()
            for (branch in branches(sql)) assertFalse("{1,3}" in branch || "0.000000001" in branch, "${compiler::class.simpleName}: $branch")
        }
    }
}
