package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#843: SQLite's own `sum()` of integers fails with "integer overflow" where the total passes
 * a long's range, where Neo4j gives a float. Integers are summed exactly, by halves, as Postgres and Oracle sum them: the integer
 * within a long's range, and past it the double nearest the total. What each store gives is the spec's (queries.yaml, "sum() of
 * integers past a long's range"; writes.yaml, "sum() of stored integers past a long's range"): this runs SQLite's steps, and
 * the edges of the range.
 */
class SqliteSumPastLongTest {

    private val json = ObjectMapper()

    private val max = Long.MAX_VALUE
    private val min = Long.MIN_VALUE

    /** A value as JSON gives it, an integer apart from a float, so `9.2E18` is not taken for a long. */
    private fun kindOf(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.bigIntegerValue()
        node.isFloatingPointNumber -> node.doubleValue()
        node.isArray -> node.map(::kindOf)
        else -> json.treeToValue(node, Any::class.java)
    }

    /** A spec row as [kindOf] reads one. */
    private fun expected(value: Any?): Any? = kindOf(json.valueToTree(value))

    /** What [cypher]'s rows give on SQLite, each its first value, or its values where there are more, as [kindOf] reads them. */
    private fun SqliteStore.values(cypher: String, parameters: Map<String, Any?> = emptyMap()): List<Any?> =
        table(cypher, parameters).map { row -> row.map { kindOf(json.readTree(it)) }.let { it.singleOrNull() ?: it } }

    @Test
    fun `the spec's steps give Neo4j's rows on SQLite`() {
        val queries = CypherSpec.load("queries.yaml").cases
        val pastLong = Regex("922337203685477|900719925474099")
        val cases = listOf(
            queries.single { it.name == "sum() of integers past a long's range" }.steps,
            CypherSpec.load("writes.yaml").cases.single { it.name == "sum() of stored integers past a long's range" }.steps,
            // The steps of the cases before that sum past a long's range, which SQLite was left out of, or failed.
            queries.single { it.name == "Aggregates of floats" }.steps.filter { "sum(" in it.cypher && pastLong.containsMatchIn(it.cypher) },
            queries.single { it.name == "A sum past a long's range, as text" }.steps,
        )
        val checked = cases.sumOf { steps ->
            SqliteStore().use { store ->
                steps.filter { it.runsOn("sqlite") }.onEach { step ->
                    val rows = store.values(step.cypher, step.parameters)
                    if (step.rows != null) assertEquals(step.rows.map(::expected), rows, step.cypher)
                }.size
            }
        }
        assertEquals(31, checked)
    }

    @Test
    fun `a total within a long's range is the integer, exactly, and past it the double nearest it`() {
        val big = java.math.BigInteger::valueOf
        SqliteStore().use { store ->
            fun sum(vararg xs: Long) = store.values("UNWIND ${xs.joinToString(", ", "[", "]")} AS x RETURN sum(x)").single()
            // At the ends, and back within them, in any order: the total, not the order, tells.
            assertEquals(big(max), sum(max))
            assertEquals(big(min), sum(min))
            assertEquals(big(max), sum(max, 0))
            assertEquals(big(max), sum(max, 1, -1))
            assertEquals(big(max), sum(1, max, -1))
            assertEquals(big(min), sum(min, -1, 1))
            assertEquals(big(min), sum(min, 1, -1))
            assertEquals(big(max), sum(max, max, -max))
            assertEquals(big(min), sum(min, min, max, 1))
            assertEquals(big(-3), sum(-1, -1, -1))
            assertEquals(big(0), sum(min, max, 1))
            // Just past them, a float.
            assertEquals(9.223372036854775807e18, sum(max, 1))
            assertEquals(-9.223372036854775807e18, sum(min, -1))
            assertEquals(1.8446744073709552e19, sum(max, max))
            assertEquals(-1.8446744073709552e19, sum(min, min))
            // Rounded once, to the nearest double, ties to even: 2^63 + 1024 is halfway to 2^63 + 2048, 2^63 + 3072 to 2^63 + 4096.
            assertEquals(9.223372036854775808e18, sum(max, 1025))
            assertEquals(9.223372036854779904e18, sum(max, 3073))
            assertEquals(9.223372036854777856e18, sum(max, 2049))
            assertEquals(-9.223372036854779904e18, sum(min, -3072))
        }
    }

    @Test
    fun `a constant, a parameter, a group and a DISTINCT sum past a long's range`() {
        SqliteStore().use { store ->
            // Of each row's, 1000 times: the double of the exact total.
            val thousand = java.math.BigDecimal(max).multiply(java.math.BigDecimal(1000)).toDouble()
            assertEquals(listOf(thousand), store.values("UNWIND range(1, 1000) AS i RETURN sum(9223372036854775807)"))
            assertEquals(listOf(thousand), store.values("UNWIND range(1, 1000) AS i RETURN sum(\$p)", mapOf("p" to max)))
            assertEquals(listOf(thousand), store.values("UNWIND range(1, 1000) AS i RETURN sum(i - i + 9223372036854775807)"))
            assertEquals(listOf(java.math.BigInteger.valueOf(1000L * -1)), store.values("UNWIND range(1, 1000) AS i RETURN sum(-1)"))
            assertEquals(
                listOf(listOf(java.math.BigInteger.ONE, 9.223372036854775807e18), listOf(java.math.BigInteger.TWO, java.math.BigInteger.valueOf(max))),
                store.values("UNWIND [[1, $max], [1, 1], [2, ${max - 1}], [2, 1]] AS p WITH p[0] AS g, p[1] AS x RETURN g, sum(x) ORDER BY g"),
            )
            assertEquals(listOf(9.223372036854775807e18), store.values("UNWIND [$max, $max, 1, 1] AS x RETURN sum(DISTINCT x)"))
            assertEquals(listOf(java.math.BigInteger.valueOf(max)), store.values("UNWIND [$max, $max] AS x RETURN sum(DISTINCT \$p)", mapOf("p" to max)))
            // Of a WITH, then summed again.
            assertEquals(listOf(1.8446744073709552e19), store.values("UNWIND [$max, 1, $max] AS x WITH x, sum(x) AS s RETURN sum(s)"))
            // An average as before, past a long's range too.
            assertEquals(listOf(9.223372036854775807e18), store.values("UNWIND [$max, $max] AS x RETURN avg(x)"))
            // A float summed as before, by SQLite's compensated sum (queries.yaml, "Float arithmetic as the statement runs").
            assertEquals(listOf(3.8), store.values("UNWIND [1, 2.5, 0.1, 0.2] AS x RETURN sum(x)"))
        }
    }

    /** The argument of each `sum(` in [sql], as far as its closing parenthesis: not a failure's `sum()`, which names it. */
    private fun sums(sql: String): List<String> = Regex("""\bsum\(""").findAll(sql).map { match ->
        var depth = 1
        var i = match.range.last + 1
        while (depth > 0) {
            when (sql[i]) {
                '(' -> depth++
                ')' -> depth--
            }
            i++
        }
        sql.substring(match.range.last + 1, i - 1)
    }.filter { it.isNotEmpty() }.toList()

    @Test
    fun `SQLite sums integers by halves, and no integer by its own sum, which fails past a long's range`() {
        val compiler = SqliteCypherCompiler("g")
        fun sql(cypher: String) = compiler.compile(cypher, mapOf("p" to 5L)).sql
        for (cypher in listOf(
            "UNWIND [1, 2] AS x RETURN sum(x)", "MATCH (n) RETURN sum(n.v)", "MATCH (n) RETURN n.g, sum(n.v)", "MATCH (n) RETURN sum(DISTINCT n.v)",
            "UNWIND [1, 2] AS x RETURN sum(1)", "UNWIND [1, 2] AS x RETURN sum(\$p)", "MATCH (n) WITH n.g AS g, sum(n.v) AS s RETURN sum(s)",
        )) {
            val compiled = sql(cypher)
            val summed = sums(compiled)
            assertTrue(summed.isNotEmpty(), compiled)
            // Each sum is of a half, so none can overflow.
            summed.forEach { assertTrue(it.endsWith(" >> 32") || it.endsWith(" & 4294967295"), "sum($it) in $compiled") }
        }
        // Integers the statement makes are told from no float; a value of open kind is summed by `total` where the group holds a float.
        assertFalse("total(" in sql("UNWIND [1, 2] AS x RETURN sum(1)"))
        assertTrue("THEN total(" in sql("MATCH (n) RETURN sum(n.v)"))
        assertTrue("THEN total(DISTINCT " in sql("MATCH (n) RETURN sum(DISTINCT n.v)"))
        // A float the statement makes is summed as before, and so is a DISTINCT sum of a constant, the constant itself.
        for (cypher in listOf("UNWIND [1, 2] AS x RETURN sum(0.5)", "UNWIND [1, 2] AS x RETURN sum(DISTINCT \$p)")) {
            val compiled = sql(cypher)
            assertFalse(" >> 32" in compiled, compiled)
            assertTrue("COALESCE(sum(" in compiled, compiled)
        }
    }
}
