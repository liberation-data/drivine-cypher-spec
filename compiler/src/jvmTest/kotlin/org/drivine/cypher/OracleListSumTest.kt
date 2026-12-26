package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a `+` of two values the statement knows are lists, and `reverse()` of one, is written as a list's alone
 * (`OracleCypherCompiler.knownListsAlone`, drivine-cypher-spec#931). Written for every kind a value may be, each `+` read
 * each side some fifty times, and a `+` of `+`s read the inner one's subquery as often again: Oracle's hard parse of the
 * `UNWIND` of four slices put together never finished (`oracle/list-sum-unwind/unwound.sql`, for the graph g), of three
 * took 29 s. Written as lists, it parses in 0.12 s and gives the same rows. No report to Oracle: the compiler works around it.
 */
class OracleListSumTest {
    private val oracle = OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true)
    private val pre = "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids "
    private val unwound = pre + "WITH ns[0..1] + ids[0..1] + ns[1..] + ids[1..] AS l UNWIND tail(l) AS x RETURN count(DISTINCT x)"

    /** How many times [sql] reads the first side its outermost `+` binds. */
    private fun outerSideReads(sql: String): Int {
        val alias = Regex("""\b(sh\d+)\.v1\b""").find(sql)?.groupValues?.get(1) ?: return 0
        return Regex("""\b$alias\.v[12]\b""").findAll(sql).count()
    }

    @Test
    fun `the SQL Oracle never planned read each side of its sums some fifty times`() {
        val before = requireNotNull(javaClass.getResource("/oracle/list-sum-unwind/unwound.sql")) { "unwound.sql" }.readText()
        assertTrue(outerSideReads(before) > 100, "${outerSideReads(before)}")
        val after = oracle.compile(unwound).sql
        assertTrue(outerSideReads(after) <= 4, "${outerSideReads(after)}")
        assertTrue(after.length < before.length / 2, "${after.length} of ${before.length}")
    }

    @Test
    fun `a sum or a reverse of lists the statement knows is written as a list's alone`() {
        listOf(
            unwound,
            pre + "WITH ns[0..1] + ids[0..1] + ns[1..] + ids[1..] AS l UNWIND reverse(l) AS x RETURN count(DISTINCT x)",
            "RETURN [1] + [2]",
            "MATCH (n:Start) WITH collect(n.k) AS ks RETURN reverse(ks)",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            assertFalse("WHEN 'string' THEN" in sql, cypher)
            // A list put together with a value that is no list appends it: not written for two lists.
            assertFalse("APPEND '\$'" in sql || "INSERT '\$[0]'" in sql, cypher)
        }
    }

    @Test
    fun `a sum or a reverse of values of any kind is written for each kind, and Postgres is as it was`() {
        listOf("MATCH (n:Start) RETURN n.a + n.b", "MATCH (n:Start) RETURN n.a + [1]", "MATCH (n:Start) RETURN reverse(n.a)").forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            assertTrue("'string'" in sql, cypher)
        }
        // Postgres writes each kind as before, lists the statement knows among them.
        val postgres = PostgresCypherCompiler("g").compile("MATCH (n:Start) WITH collect(n.k) AS ks RETURN reverse(ks)").sql
        assertTrue("'string'" in postgres, postgres.take(400))
    }
}
