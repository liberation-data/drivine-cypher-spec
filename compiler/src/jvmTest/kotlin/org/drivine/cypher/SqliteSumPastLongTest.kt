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

    @Test
    fun `values of open kind, floats in the group, NaN and the infinities, and values that are no number`() {
        SqliteStore().use { store ->
            store.rows(
                "CREATE (:P {g: 'int', v: $max}), (:P {g: 'int', v: 1}), (:P {g: 'mixed', v: 2.5}), (:P {g: 'mixed', v: $max}), " +
                    "(:P {g: 'whole', v: 1.0}), (:P {g: 'whole', v: 2}), (:P {g: 'text', v: 'x'}), (:P {g: 'text', v: 1}), " +
                    "(:P {g: 'truth', v: true}), (:P {g: 'duration', v: duration('P1D')})",
            )
            fun sum(g: String, distinct: String = "") = store.run("MATCH (n:P) WHERE n.g = '$g' RETURN sum($distinct n.v)")
            // A float in the group sums it as floats, by `total`, though the integers alone pass a long's range; a float whole too.
            assertEquals("[9.2233720368547758e+18]", sum("int"))
            assertEquals("[9.2233720368547758e+18]", sum("mixed"))
            assertEquals("[3.0]", sum("whole"))
            assertEquals("[3.0]", sum("whole", "DISTINCT"))
            assertEquals(
                listOf(listOf("int", 9.223372036854775807e18), listOf("mixed", 9.223372036854775807e18), listOf("whole", 3.0)),
                store.values("MATCH (n:P) WHERE n.g IN ['int', 'mixed', 'whole'] RETURN n.g, sum(n.v) ORDER BY n.g"),
            )
            // Read in a CALL's query, and of a variable a WITH carries.
            assertEquals("[9.2233720368547758e+18]", store.run("CALL { MATCH (n:P) WHERE n.g = 'int' RETURN sum(n.v) AS s } RETURN s"))
            assertEquals("[9.2233720368547758e+18]", store.run("MATCH (n:P) WHERE n.g = 'int' WITH n.g AS g, n.v AS v RETURN sum(v)"))
            // A value that is no number fails the statement by name, as before.
            assertTrue(sum("text").contains("sum() and avg() take integers, floats and durations alone"), sum("text"))
            assertTrue(sum("truth").contains("sum() and avg() take integers, floats and durations alone"), sum("truth"))
            assertTrue(sum("duration").contains("A sum or an average of durations isn't worked out yet"), sum("duration"))
            // NaN and an infinity beside integers past a long's range, written and given.
            assertEquals("[{\"\$numberDouble\":\"NaN\"}]", store.run("UNWIND [$max, 1, 0.0 / 0.0] AS x RETURN sum(x)"))
            assertEquals("[9.0e+999]", store.run("UNWIND [$max, 1, 1.0 / 0.0] AS x RETURN sum(x)"))
            assertEquals("[{\"\$numberDouble\":\"NaN\"}]", store.run("UNWIND \$l AS x RETURN sum(x)", mapOf("l" to listOf(max, 1L, Double.NaN))))
            assertEquals("[9.0e+999]", store.run("UNWIND \$l AS x RETURN sum(x)", mapOf("l" to listOf(max, 1L, Double.POSITIVE_INFINITY))))
            // A whole number past a long's range that the store holds, which no library wrote as a float, is read as a float
            // (LongOverflowTest), so it is summed as one, not cut to a long's end.
            store.rows("CREATE (:B {v: \$b}), (:B {v: 1})", mapOf("b" to java.math.BigInteger("10000000000000000000")))
            assertEquals(listOf(1.0e19), store.values("MATCH (n:B) RETURN sum(n.v)"))
            assertEquals(listOf(1.0e19), store.values("MATCH (n:B) RETURN sum(DISTINCT n.v)"))
            // A float given is summed as one: no fraction is cut.
            assertEquals(listOf(1.0), store.values("UNWIND [1, 2] AS x RETURN sum(\$p)", mapOf("p" to 0.5)))
            assertEquals(listOf(4.0), store.values("UNWIND [1, 2] AS x RETURN sum(x + \$p)", mapOf("p" to 0.5)))
        }
    }

    @Test
    fun `a DISTINCT sum of a subquery that reads a row's variable is of each row's value, not a constant's`() {
        SqliteStore().use { store ->
            store.rows("UNWIND [1, 2, 3] AS i CREATE (:Q {v: i})")
            val third = 3074457345618258602L
            // A COUNT of each row's, 1, 2 and 3 times a third of a long's greatest: past a long's range, where SQLite's own sum failed.
            assertEquals(listOf(1.8446744073709552e19), store.values("UNWIND [1, 2, 3] AS i RETURN sum(DISTINCT COUNT { MATCH (m:Q) WHERE m.v <= i } * $third)"))
            assertEquals(listOf(1.8446744073709552e19), store.values("UNWIND [1, 2, 3, 3] AS i RETURN sum(DISTINCT COUNT { MATCH (m:Q) WHERE m.v <= i } * $third)"))
            // One that reads none is the same on each row: summed once.
            assertEquals(listOf(java.math.BigInteger.valueOf(3 * third)), store.values("UNWIND [1, 2, 3] AS i RETURN sum(DISTINCT COUNT { MATCH (m:Q) } * $third)"))
        }
        // Postgres's sum of one is right inline, of the query's own group, and is written as it was: no subquery of its own.
        val postgres = org.drivine.cypher.sql.PostgresCypherCompiler("g").compile("UNWIND [1, 2, 3] AS i RETURN sum(DISTINCT COUNT { MATCH (m:Q) WHERE m.v <= i })").sql
        assertFalse(" AS s, sum(" in postgres, postgres)
        assertTrue(" AS s, sum(" in org.drivine.cypher.sql.PostgresCypherCompiler("g").compile("UNWIND [1, 2, 3] AS i RETURN sum(DISTINCT i)").sql)
    }

    @Test
    fun `of 1 and 1_0, DISTINCT keeps the first, as Neo4j and SQLite's own sum keep it`() {
        SqliteStore().use { store ->
            store.rows(
                "CREATE (:P {g: 'first', v: 1}), (:P {g: 'first', v: 1.0}), (:P {g: 'later', v: 1.0}), (:P {g: 'later', v: 1}), " +
                    "(:P {g: 'past', v: $max}), (:P {g: 'past', v: 1}), (:P {g: 'past', v: 1.0})",
            )
            fun sum(g: String) = store.run("MATCH (n:P) WHERE n.g = '$g' RETURN sum(DISTINCT n.v)")
            assertEquals("[1]", sum("first"))
            assertEquals("[1.0]", sum("later"))
            // The integers kept pass a long's range: the double nearest their total, where SQLite's own sum failed.
            assertEquals("[9.2233720368547758e+18]", sum("past"))
            // In groups, each group's values kept tell its kind.
            assertEquals(
                listOf(listOf("first", java.math.BigInteger.ONE), listOf("later", 1.0), listOf("past", 9.223372036854775807e18)),
                store.values("MATCH (n:P) RETURN n.g, sum(DISTINCT n.v) ORDER BY n.g"),
            )
            assertEquals("[1]", store.run("UNWIND [1, 1.0] AS x RETURN sum(DISTINCT x)"))
            assertEquals("[1.0]", store.run("UNWIND [1.0, 1] AS x RETURN sum(DISTINCT x)"))
            assertEquals("[3.5]", store.run("UNWIND [1, 1.0, 2.5] AS x RETURN sum(DISTINCT x)"))
        }
    }

    @Test
    fun `the halves' sums are put together exactly, with one rounding past a long's range, past 2^85 too`() {
        val big = java.math.BigInteger::valueOf
        val two32 = java.math.BigInteger.ONE.shiftLeft(32)
        val random = kotlin.random.Random(843)
        // The high and the low halves' sums of a group, the low from 0: at the ends of a long's range and of an int's, and where
        // `k` is past 2^53, which multiplied by 2^32 as it is and then added to rounds twice, an ulp off (2^53 + 1 is a tie).
        val pairs = listOf(
            0L to 0L, -1L to 0L, -1L to 4294967295L, Int.MAX_VALUE.toLong() to 4294967295L, Int.MIN_VALUE.toLong() to 0L,
            Int.MAX_VALUE.toLong() to 4294967296L, Int.MIN_VALUE.toLong() - 1 to 4294967295L, Int.MIN_VALUE.toLong() - 1 to 4294967296L,
            (1L shl 53) + 1 to 1L, (1L shl 53) + 1 to 0L, -(1L shl 53) - 3 to 4294967295L, (1L shl 62) - 1 to Long.MAX_VALUE,
            -(1L shl 62) to 0L, 0L to Long.MAX_VALUE, (1L shl 54) + 3 to 5L,
        ) + List(2000) {
            val high = random.nextLong(-(1L shl 62), 1L shl 62) shr random.nextInt(63)
            high to (random.nextLong(0, Long.MAX_VALUE) shr random.nextInt(63))
        }
        SqliteHost.connection().use { c ->
            c.prepareStatement("SELECT ${SqliteCypherCompiler.byHalves("?1", "?2")}").use { s ->
                for ((high, low) in pairs) {
                    s.setLong(1, high)
                    s.setLong(2, low)
                    val total = big(high).multiply(two32).add(big(low))
                    val expected: Any = if (total.bitLength() < 64) total.toLong() else total.toDouble()
                    val given = s.executeQuery().use { r -> r.next(); r.getObject(1).let { if (it is Int) it.toLong() else it } }
                    assertEquals(expected, given, "$high * 2^32 + $low")
                }
            }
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
