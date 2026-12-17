package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Postgres a float is worked out in `float8`, as Neo4j works it out in doubles, and an integer exactly in `numeric` (#793).
 * The rows are queries.yaml's and writes.yaml's, run on each store by each library: this pins what each form compiles to.
 */
class PostgresFloatArithmeticTest {

    private fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    @Test
    fun `integers the statement makes are worked out exactly, with no double`() {
        listOf(
            "RETURN 2 * 3", "RETURN 7 - 3", "RETURN 1 + 2", "RETURN 7 % 3", "MATCH (n) RETURN count(*) + 1", "MATCH (n) RETURN size(n.l) * 2",
            "RETURN \$a * \$b", "UNWIND [1] AS x RETURN -x", "MATCH (n) RETURN count(*) / 2", "MATCH (n) RETURN size(n.l) % \$b",
            "MATCH (n) RETURN count(*) % 2", "MATCH (n) RETURN size(n.l) / 2 - 1",
        ).forEach { cypher ->
            assertFalse("float8" in sql(cypher, mapOf("a" to 2L, "b" to 3L)), "$cypher:\n${sql(cypher, mapOf("a" to 2L, "b" to 3L))}")
        }
    }

    @Test
    fun `integers the statement makes are divided exactly where it is given NaN or an infinity too`() {
        // Given NaN, a quotient by a float zero is worked out as Java's: a quotient of integers is never a float's still.
        val sql = sql("MATCH (n) RETURN size(n.l) / size(n.m) AS q, \$n AS n", mapOf("n" to Double.NaN))
        assertFalse("float8" in sql, sql)
    }

    @Test
    fun `a float written is known as it is compiled, and a value read is told by its scale as the statement runs`() {
        val written = sql("RETURN 3 * 0.1")
        val scale = Regex("""\bscale\(""")
        assertTrue("float8" in written && !scale.containsMatchIn(written), written)
        val read = sql("MATCH (n) RETURN n.f * n.g")
        assertTrue("float8" in read && scale.containsMatchIn(read), read)
        // Of a float, ^ and % too, and a sum.
        listOf("RETURN 2.0 ^ 0.5", "RETURN 0.3 % 0.1", "UNWIND [0.1] AS x RETURN sum(x)").forEach { assertTrue("float8" in sql(it), it) }
    }

    @Test
    fun `each side float8 reads is null unless it is within a double's range, so Postgres works out none past it as it plans`() {
        // Postgres works a CASE's branches out as it plans, where their sides are constants: 1e308 * 10 in float8 fails
        // ("value out of range: overflow"), where the CASE would not take it.
        listOf("RETURN 1e308 * 10", "RETURN 1e-200 * 1e-200", "RETURN \$a * \$b", "RETURN 1e300 % 0.7").forEach { cypher ->
            val sql = sql(cypher, mapOf("a" to 1e308, "b" to 10.0))
            // Each side read as `float8` is a CASE that gives null unless the test holds: none is cast as it is, bound or written.
            assertTrue(Regex("""END AS float8\)""").findAll(sql).count() >= 2, "$cypher:\n$sql")
            assertFalse(Regex("""CAST\((sh[0-9]+\.v[0-9]+|CASE WHEN jsonb_typeof\([^()]*\) = 'number' THEN [^()]*\([^()]*\)[^()]* END) AS float8\)""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `an aggregate known an integer is so only in the term it stands in for, not in another term, nor in a variable so named`() {
        // The probe of `count(*) + 1` reads count(*) as `#over1`; a later item that names a variable `#over1` reads a float.
        val sql = sql("WITH 0.1 AS `#over1` RETURN count(*) + 1 AS a, `#over1` * 3 AS b")
        // Worked out in doubles, bound once ([inDoubles]), not as `numeric`'s product of the two.
        assertFalse(Regex("""to_jsonb\(\(CASE WHEN jsonb_typeof\(w[0-9]+\.c1\) = 'number'""").containsMatchIn(sql), sql)
    }

    @Test
    fun `toFloat of a number past 2^53 is the double nearest it, as an integer worked out with a float is`() {
        // 9007199254740993 * 1.0 is 9007199254740992.0 in doubles: toFloat(9007199254740993) kept the integer's digits.
        listOf("UNWIND [9007199254740993] AS x RETURN toFloat(x)", "UNWIND ['9007199254740993'] AS x RETURN toFloat(x)").forEach { cypher ->
            val sql = sql(cypher)
            assertTrue(Regex("""CASE WHEN abs\((\S+)\) BETWEEN 9007199254740992 AND 1e308 THEN CAST\(CAST\(CAST\(CASE WHEN abs\(\1\) BETWEEN 9007199254740992 AND 1e308 THEN \1 END AS float8\) AS text\) AS numeric\)""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `a sum of a value of no column is written in the query, where a subquery would sum it over its own one row`() {
        // Postgres puts an aggregate of no column in the subquery it is written in, so sum(0.5) over three rows was 0.5 for each.
        listOf("UNWIND [1, 2, 3] AS x RETURN sum(0.5)", "UNWIND [1, 2, 3] AS x RETURN sum(\$p)", "MATCH (n) RETURN sum(1 + 2)").forEach { cypher ->
            val sql = sql(cypher, mapOf("p" to 0.25))
            assertTrue("CASE WHEN scale(sum(" in sql && "FROM (SELECT sum(" !in sql, "$cypher:\n$sql")
        }
        // A value of each row is summed once, in a subquery of its own, where the aggregate is the group's.
        listOf("UNWIND [1, 2, 3] AS x RETURN sum(x * 0.5)", "UNWIND [1, 2, 3] AS x WITH 0.5 AS c, x RETURN sum(c)").forEach { cypher ->
            val sql = sql(cypher)
            assertTrue("FROM (SELECT sum(" in sql && "CASE WHEN scale(sum(" !in sql, "$cypher:\n$sql")
        }
    }

    @Test
    fun `a sum's doubles are rounded to a double's least places, so a number float8 would read as no double is read as 0`() {
        // float8 fails a text that strtod rounds to 0 ("out of range"): 1e-326, the exact product of 1e-163 * 1e-163, under 330
        // places; and under 323, the least doubles were rounded off: 4.9e-324 was 0, 1.5e-323 was 2.0e-323. 324 keeps each double.
        val sql = sql("UNWIND [1e-163] AS x RETURN sum(x * x)")
        assertTrue(", 324) AS float8)" in sql, sql)
        listOf(4.9e-324, 1.5e-323, 2.2250738585072014e-308, 1e-310).forEach { d ->
            assertEquals(d, java.math.BigDecimal(d).setScale(324, java.math.RoundingMode.HALF_UP).toDouble(), "$d")
        }
        assertEquals(0.0, java.math.BigDecimal("1e-326").setScale(324, java.math.RoundingMode.HALF_UP).toDouble())
    }

    @Test
    fun `a remainder of floats is worked out exactly, as Java's %, by each step the SQL takes, for every pair it admits`() {
        // The remainder's SQL ([PostgresCypherCompiler.remainder]) step by step in Kotlin's doubles, which are float8's: the
        // quotient, Dekker's product of it and the divisor split by Veltkamp's 2^27 + 1, and the correction by the divisor.
        fun split(v: Double) = 134217729.0 * v - (134217729.0 * v - v)
        fun inDoubles(x: Double, divisor: Double): Double {
            val (s, y) = x to kotlin.math.abs(divisor)
            val q = kotlin.math.truncate(kotlin.math.abs(s) / y)
            val (p, yh, qh) = Triple(q * y, split(y), split(q))
            val error = (((yh * qh - p) + yh * (q - qh)) + (y - yh) * qh) + (y - yh) * (q - qh)
            val r = (kotlin.math.abs(s) - p) - error
            return kotlin.math.sign(s) * (if (r < 0) r + y else if (r >= y) r - y else r)
        }
        // The wide branch: each double's exact value ([exactValue]), as the SQL works it out, and `numeric`'s mod of the two.
        // Its exponent from the least double's, -1074, to the greatest's, and scaled in two halves, so no power of two passes a
        // double's range, the doubles below its normal range among them (#809).
        fun exactValue(v: Double): BigDecimal {
            val estimate = kotlin.math.floor(kotlin.math.ln(v) / kotlin.math.ln(2.0)).toInt().coerceIn(-1074, 1023)
            val scaled = v / Math.pow(2.0, estimate.toDouble())
            val e = estimate + (if (scaled >= 2) 1 else if (estimate > -1074 && scaled < 1) -1 else 0)
            val half = (52 - e) / 2
            val whole = BigDecimal((v * Math.pow(2.0, half.toDouble()) * Math.pow(2.0, (52 - e - half).toDouble())).toLong())
            return whole * (if (e >= 52) BigDecimal(2).pow(e - 52) else BigDecimal(5).pow(52 - e) * BigDecimal("1e-${52 - e}"))
        }
        fun wide(x: Double, y: Double) = kotlin.math.sign(x) * exactValue(kotlin.math.abs(x)).remainder(exactValue(kotlin.math.abs(y))).toDouble()
        val random = Random(793)
        fun double(least: Int, most: Int) = (if (random.nextBoolean()) -1 else 1) * (1 + random.nextDouble()) * Math.pow(2.0, random.nextInt(least, most).toDouble())
        val pairs = buildList {
            repeat(50_000) { add(double(-960, 960) to double(-960, 960)) }
            // Across a double's whole range, those below its normal range among them, which only the wide branch takes.
            repeat(20_000) { add(double(-1074, 1024) to double(-1074, 1024)) }
            // Near a multiple of the divisor, a quotient up to 2^53, where the division rounds to the next whole number.
            repeat(50_000) {
                val y = double(-960, 900)
                val q = kotlin.math.floor(random.nextDouble() * Math.pow(2.0, random.nextInt(0, 54).toDouble()))
                var x = q * y
                repeat(random.nextInt(-3, 4).let { kotlin.math.abs(it) }) { x = if (random.nextBoolean()) Math.nextUp(x) else Math.nextDown(x) }
                add(x to y)
            }
            listOf(1e290, 1e-290, 1e-307, 0.3, 0.1, 1.0, Math.pow(2.0, 53.0), Math.nextDown(Math.pow(2.0, 53.0)), Math.nextUp(1.0), 1e-292, Double.MAX_VALUE / 2, Math.pow(2.0, -970.0),
                Double.MAX_VALUE, Double.MIN_VALUE, java.lang.Double.MIN_NORMAL, 1e-310, 3e-320)
                .let { edges -> edges.forEach { a -> edges.forEach { b -> add(a to b); add(-a to b); add(Math.nextUp(a) to Math.nextDown(b)) } } }
        }
        var (inBounds, wideOnes) = 0 to 0
        pairs.forEach { (x, y) ->
            val (a, b) = kotlin.math.abs(x) to kotlin.math.abs(y)
            // The SQL tests the decimals written, which a double may be a part in 2^53 from: here a test a little wider than the SQL's.
            if ((x == 0.0 || a in 1e-307..1e290) && b in 1e-290..1e290 && BigDecimal(a) < BigDecimal(Math.pow(2.0, 53.0)) * BigDecimal(b) * BigDecimal("1.0000000000000005")) {
                inBounds++
                assertEquals(x % y, inDoubles(x, y), "$x % $y")
            }
            if (a in Double.MIN_VALUE..Double.MAX_VALUE && b in Double.MIN_VALUE..Double.MAX_VALUE) {
                wideOnes++
                assertEquals(x % y, wide(x, y), "$x % $y")
                assertEquals(0, BigDecimal(a).compareTo(exactValue(a)), "$a")
            }
        }
        assertTrue(inBounds > 75_000 && wideOnes > 75_000, "$inBounds, $wideOnes")
    }

    @Test
    fun `a remainder of floats works out a quotient in doubles only where it is at least 1, as float8 fails one that is 0`() {
        // 1e-200 % 1e200: trunc(1e-200 / 1e200) in float8 failed ("value out of range: underflow"), where the remainder is 1e-200.
        listOf("RETURN 1e-200 % 1e200", "UNWIND [1e-300] AS x RETURN x % 1e30", "MATCH (n) RETURN n.t % n.u").forEach { cypher ->
            val sql = sql(cypher)
            assertTrue(Regex("""\) BETWEEN abs\(.+\) AND 9007199254740992 \* abs\(""").containsMatchIn(sql), "$cypher:\n$sql")
        }
    }

    @Test
    fun `a remainder of floats past the bounds takes the exact values the model above works out, each double's from the least to the greatest`() {
        // The steps the remainder's model ([exactValue] there) takes, in the SQL (#809): both sides from the least double, 2^-1074,
        // to the greatest; the exponent clamped to -1074..1023 and put down only above -1074; and the scaling in two halves.
        val sql = sql("MATCH (n) RETURN n.t % n.u")
        val bounds = Regex("""BETWEEN (\S+) AND 1\.7976931348623158e308""").findAll(sql).map { it.groupValues[1] }.toList()
        assertTrue(bounds.size >= 2 && bounds.all { it == "2.4703282292062328e-324" }, "$bounds:\n$sql")
        assertTrue("LEAST(GREATEST(CAST(floor(ln(" in sql && "AS integer), -1074), 1023) AS e)" in sql, sql)
        assertTrue(Regex("""WHEN (\w+)\.e > -1074 AND \1\.v / power\(""").containsMatchIn(sql), sql)
        assertTrue(Regex("""power\(CAST\(2 AS float8\), \(52 - (\w+)\.e\) / 2\) \* power\(CAST\(2 AS float8\), 52 - \1\.e - \(52 - \1\.e\) / 2\)""").containsMatchIn(sql), sql)
    }
}
