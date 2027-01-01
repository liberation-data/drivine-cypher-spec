package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.SqliteTemporalSql
import org.drivine.cypher.sql.Temporal
import org.drivine.cypher.sql.TemporalArithmeticFunction
import org.drivine.cypher.sql.Temporals
import org.drivine.cypher.store.OracleSql
import org.drivine.cypher.store.ValueLayout
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #254: a duration multiplied or divided by a number gives what Neo4j gives, on every SQL store. Neo4j multiplies each part of a
 * duration by a whole number exactly, and scales it by a float, or divides it by any number, in doubles
 * (`DurationValue.approximate`): each part scaled, the months cut toward zero and what they leave carried into the days, the days
 * cut and carried into the seconds, the seconds into the nanoseconds. The SQL stores worked it out in exact decimals, so
 * `duration('P1M') / 2.5` was `P12DT4H11M38.4S` where Neo4j gives `…38.399999999S`.
 *
 * Each case of `duration/neo4j-scaled.tsv` was measured on Neo4j 2026.11: 80 durations of random parts times or divided by a whole
 * number or a float, and 18 edges (a nanosecond halved, either way of zero; a month over 7; the openCypher TCK's Temporal8). Each
 * is checked on SQLite, whose statement scales a duration by the host function ([SqliteCypherCompiler.scaled]), and on the host
 * function given the duration as the store holds it; and the doubles the inline SQL of Postgres and Oracle work out, the shared
 * builder's ([Temporals.approximated]), are worked out by SQLite's own IEEE doubles, as those stores' are. Postgres and Oracle
 * aren't run here: what their SQL is made of is checked instead.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DurationScaledTest {

    private val connection: Connection = SqliteHost.connection()

    @AfterAll
    fun close() = connection.close()

    /** A case: the statement, the duration's Cypher, the operator, the number's Cypher, and Neo4j's months, days and seconds. */
    private class Case(val cypher: String, val duration: String, val operator: String, val number: String, val want: Triple<BigDecimal, BigDecimal, BigDecimal>) {
        val float get() = number.any { it == '.' || it == 'e' || it == 'E' }
        override fun toString() = cypher
    }

    private val cases: List<Case> = javaClass.getResource("/duration/neo4j-scaled.tsv")!!.readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val (cypher, neo4j) = line.split('\t')
            val (duration, operator, number) = STATEMENT.matchEntire(cypher)!!.destructured
            val (m, d, s) = ISO_DURATION.matchEntire(neo4j)!!.destructured
            Case(cypher, duration, operator, number, Triple(BigDecimal.parseString(m), BigDecimal.parseString(d), BigDecimal.parseString(s)))
        }

    @Test
    fun `each case measured on Neo4j is read`() {
        assertEquals(98, cases.size)
        assertTrue(cases.count { it.operator == "*" && !it.float } > 5 && cases.count { it.float } > 20 && cases.count { it.operator == "/" && !it.float } > 20)
    }

    @Test
    fun `a duration the statement scales gives Neo4j's answer on SQLite, by the host function`() {
        val differ = cases.mapNotNull { case ->
            val got = runCatching { parts(value("RETURN ${case.duration} ${case.operator} ${case.number} AS r")) }.getOrElse { "fails: ${it.message}" }
            if (got == case.want) null else "$case: got $got, Neo4j ${case.want}"
        }
        assertTrue(differ.isEmpty(), "${differ.size} of ${cases.size} differ:\n${differ.joinToString("\n")}")
    }

    @Test
    fun `the host function gives Neo4j's answer for a duration read from the store, the number given as SQL's or as JSON`() {
        val differ = cases.flatMap { case ->
            val tag = CypherJson.writeValueAsString(ValueLayout.tag(Temporal.DURATION, canonical(case.duration)))
            val sql: Any = if (case.float) case.number.toDouble() else case.number.toLong()
            listOf(sql, case.number).mapNotNull { number ->
                val got = runCatching { parts(call(case.operator, tag, number)!!) }.getOrElse { "fails: ${it.message}" }
                if (got == case.want) null else "$case, ${number::class.simpleName} $number: got $got, Neo4j ${case.want}"
            }
        }
        assertTrue(differ.isEmpty(), "${differ.size} differ:\n${differ.joinToString("\n")}")
    }

    @Test
    fun `the doubles of the inline SQL of Postgres and Oracle, worked out in a store's IEEE doubles, give Neo4j's answer`() {
        val inline: (List<String>, (List<String>) -> String) -> String = { texts, body -> body(texts) }
        val sqlite = SqliteTemporalSql(inline)
        val temporals = Temporals(sqlite, inline)
        // Times a whole number, each part is multiplied exactly, in decimals: no doubles to check.
        val scaled = cases.filter { it.operator == "/" || it.float }
        val differ = scaled.mapNotNull { case ->
            val (months, days, seconds, nanos) = held(canonical(case.duration))
            val sql = temporals.approximated("$months", "$days", "$seconds", "$nanos", sqlite.double("?1"), case.operator) { a ->
                "SELECT ${a.months}, ${a.days}, ${a.seconds}, ${a.nanos}, ${a.past}"
            }
            val got = connection.prepareStatement(sql).use { s ->
                s.setDouble(1, case.number.toDouble())
                s.executeQuery().use { r ->
                    r.next()
                    assertEquals(0, r.getInt(5), "$case is within a Long")
                    val nanosOf = BigDecimal.fromLong(r.getLong(3)) + BigDecimal.fromLong(r.getLong(4)) * NANO
                    Triple(BigDecimal.fromLong(r.getLong(1)), BigDecimal.fromLong(r.getLong(2)), nanosOf)
                }
            }
            if (got == case.want) null else "$case: got $got, Neo4j ${case.want}"
        }
        assertTrue(differ.isEmpty(), "${differ.size} of ${scaled.size} differ:\n${differ.joinToString("\n")}")
        assertTrue(scaled.size > 70, "${scaled.size}")
    }

    @Test
    fun `times a whole number, each part is multiplied exactly, past the 53 bits a double holds, as Neo4j multiplies longs`() {
        // 9007199254740993 nanoseconds: 2^53 + 1, which no double holds.
        assertEquals("\"PT2501H59M59.254740993S\"", value("RETURN toString(duration('PT0.000000001S') * 9007199254740993) AS r"))
        // Divided, by a whole number too, in doubles: a nanosecond over 2 is half of one, cut to none.
        assertEquals("\"PT0S\"", value("RETURN toString(duration('PT0.000000001S') / 2) AS r"))
        // A float that is whole is a float still: in doubles.
        assertEquals("\"PT1.5S\"", value("RETURN toString(duration('PT0.5S') * 3.0) AS r"))
        // Where the two differ: 2^53 + 1 seconds times 1 are kept, times 1.0 are a double's, 2^53, as Neo4j's approximate gives.
        // Written, given and read from the store alike, the host function telling SQLite's INTEGER from its REAL.
        val exact = "PT2501999792983H36M33S"
        val inDoubles = "PT2501999792983H36M32S"
        SqliteStore().use { store ->
            store.run("CREATE (:T {d: duration({seconds: 9007199254740993}), one: 1, whole: 1.0})")
            mapOf(
                "RETURN toString(duration({seconds: 9007199254740993}) * 1) AS r" to exact,
                "RETURN toString(duration({seconds: 9007199254740993}) * 1.0) AS r" to inDoubles,
                "MATCH (n:T) RETURN toString(n.d * n.one) AS r" to exact,
                "MATCH (n:T) RETURN toString(n.d * n.whole) AS r" to inDoubles,
                "MATCH (n:T) RETURN toString(n.whole * duration({seconds: 9007199254740993})) AS r" to inDoubles,
            ).forEach { (cypher, want) -> assertEquals(listOf("\"$want\""), store.rows(cypher), cypher) }
            mapOf(1L to exact, 1.0 to inDoubles).forEach { (k, want) ->
                assertEquals(listOf("\"$want\""), store.rows("RETURN toString(duration({seconds: 9007199254740993}) * \$k) AS r", mapOf("k" to k)), "$k")
            }
        }
    }

    @Test
    fun `a part past a Long, scaled in doubles, fails by name, and so does one times a whole number`() {
        listOf(
            "RETURN duration('PT1S') * 1e19 AS r", "RETURN duration('P1M') / 1e-13 AS r", "RETURN duration('PT0.5S') * 20000000000 AS r",
        ).forEach { cypher ->
            val failure = runCatching { value(cypher) }.exceptionOrNull()
            assertTrue(failure?.message?.contains(Temporals.PAST_LONG) == true, "$cypher: $failure")
        }
        assertTrue(runCatching { value("RETURN duration('P1D') / 0 AS r") }.exceptionOrNull()?.message?.contains("/ by zero") == true)
    }

    @Test
    fun `the inline SQL of Postgres and Oracle finds a part past a Long as Neo4j's safeDoubleToLong does, 2^63 itself within`() {
        val inline: (List<String>, (List<String>) -> String) -> String = { texts, body -> body(texts) }
        val sqlite = SqliteTemporalSql(inline)
        val temporals = Temporals(sqlite, inline)
        // Months, days, seconds and nanoseconds, the operator and the factor: whether a part scaled passes a Long.
        mapOf(
            Triple(listOf(0L, 0L, 1L, 0L), "*", 1e19) to 1,
            Triple(listOf(0L, 0L, 0L, 500000000L), "*", 1e11) to 1,
            Triple(listOf(0L, 1L, 0L, 0L), "/", 1e-19) to 1,
            Triple(listOf(0L, 0L, -1L, 0L), "*", 1e19) to 1,
            // Neo4j compares with the double of Long.MAX_VALUE, 2^63: a part of exactly that is no failure there.
            Triple(listOf(0L, 0L, 1L, 0L), "*", 9.223372036854775808E18) to 0,
            Triple(listOf(0L, 0L, -1L, 0L), "*", 9.223372036854775808E18) to 0,
            // An infinity passes a Long, as Java compares it.
            Triple(listOf(14L, 0L, 0L, 0L), "*", Double.POSITIVE_INFINITY) to 1,
        ).forEach { (case, want) ->
            val (parts, operator, factor) = case
            val (months, days, seconds, nanos) = parts
            val sql = temporals.approximated("$months", "$days", "$seconds", "$nanos", sqlite.double("?1"), operator) { a -> "SELECT ${a.past}" }
            val past = connection.prepareStatement(sql).use { s ->
                s.setDouble(1, factor)
                s.executeQuery().use { r -> r.next(); r.getInt(1) }
            }
            assertEquals(want, past, "$parts $operator $factor")
        }
    }

    @Test
    fun `Postgres works the scaled parts out in float8, and casts them back whole by bigint, which keeps all their digits`() {
        val sql = PostgresCypherCompiler("g").compile("RETURN duration('P1M') / 7 AS r", emptyMap()).sql
        assertTrue("CAST(2629746000000000 AS double precision)" in sql && "CAST(86400000000000 AS double precision)" in sql, sql)
        assertTrue(Regex("""CAST\(trunc\(sh\d+\.v1\) AS bigint\)""").containsMatchIn(sql), sql)
        // Not numeric's division, to 20 places, which was exact.
        assertFalse(", 20) / " in sql, sql)
    }

    @Test
    fun `Oracle works them out in BINARY_DOUBLE, and fails a division by an integer zero as NUMBER's division does`() {
        val sql = OracleCypherCompiler("g").compile("RETURN duration('P1M') / \$k AS r", mapOf("k" to 2.5)).sql
        assertTrue("2629746000000000d * (" in sql && "TO_BINARY_DOUBLE(" in sql, sql)
        assertTrue(Regex("""THEN TO_BINARY_DOUBLE\((sh\d+\.v\d+) \+ 0 / \1\) ELSE """).containsMatchIn(sql), sql)
        // The divisor is read as a double, NaN and the infinities among them, which a NUMBER holds none of; NaN is a long's 0, and
        // passes none, where Oracle orders it past every number.
        assertTrue("RETURNING BINARY_DOUBLE" in sql, sql)
        assertTrue(Regex("""CASE WHEN TRUNC\(.+?\) IS NAN THEN 0 WHEN""").containsMatchIn(sql), sql)
        assertTrue(Regex("""> 9223372036854775808 AND \S+ IS NOT NAN OR""").containsMatchIn(sql), sql)
        // A part scaled to NaN fails by name, as Neo4j 2026.11.0 fails it (#899).
        assertTrue("IS NAN) THEN CAST(TO_NUMBER('${FailCode.DURATION_OVERFLOW(Temporals.PAST_LONG).text} ' || 'a duration scaled to a part of NaN')" in sql, sql)
    }

    @Test
    fun `Postgres divides a double by a float zero as Java does, where float8 fails, and reads NaN as no part past a Long, and as a long's 0`() {
        val sql = PostgresCypherCompiler("g").compile("RETURN duration('P1M') / 0.0 AS r", emptyMap()).sql
        assertTrue(Regex(""" = 0 THEN CAST\(sh\d+\.v\d+ AS double precision\) \* 'Infinity'::float8 ELSE """).containsMatchIn(sql), sql)
        assertTrue(Regex("""> 9223372036854775808 AND \S+ <> 'NaN'::float8 OR""").containsMatchIn(sql), sql)
        assertTrue(Regex("""CASE WHEN trunc\(sh\d+\.v\d+\) = 'NaN'::float8 THEN CAST\(0 AS bigint\)""").containsMatchIn(sql), sql)
        // A part scaled to NaN fails by name, as Neo4j 2026.11.0 fails it (#899).
        assertTrue(Regex("""= 'NaN'::float8\) THEN [^']{0,80}'22015>22N28\|A duration whose length""").containsMatchIn(sql) && "'a duration scaled to a part of NaN'" in sql, sql)
        // Only an integer zero fails, by numeric's division.
        assertTrue(Regex("""THEN CAST\((sh\d+\.v\d+) \+ 0 / \1 AS double precision\) ELSE""").containsMatchIn(sql), sql)
    }

    @Test
    fun `by a float zero, NaN or an infinity, a duration is scaled as Java scales doubles, and by an integer zero it fails, on SQLite`() {
        SqliteStore().use { store ->
            // Measured on Neo4j 2026.11.0: months of 0 are NaN, which makes each part after them NaN, and fails as past a Long, where
            // 2026.10.1 made each 0 as a long, PT0S (#899). Divided by an infinity, each part is 0: PT0S.
            listOf(
                "RETURN toString(duration('P1D') / \$k) AS r" to 0.0, "RETURN toString(duration('P1D') / \$k) AS r" to -0.0,
                "RETURN toString(duration('P1D') * \$k) AS r" to Double.NaN, "RETURN toString(duration('P1D') * \$k) AS r" to Double.POSITIVE_INFINITY,
                "RETURN toString(\$k * duration('PT1S')) AS r" to Double.NEGATIVE_INFINITY, "RETURN toString(duration('P1D') / \$k) AS r" to Double.NaN,
            ).forEach { (cypher, k) ->
                val failure = runCatching { store.rows(cypher, mapOf("k" to k)) }.exceptionOrNull()
                assertTrue(failure?.message?.contains("${Temporals.PAST_LONG} a duration scaled to a part of NaN") == true, "$cypher, $k: $failure")
            }
            listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY).forEach { k ->
                assertEquals(listOf("\"PT0S\""), store.rows("RETURN toString(duration('P1D') / \$k) AS r", mapOf("k" to k)), "$k")
            }
            store.run("CREATE (:T {d: duration('P1D'), y: duration('P1Y'), zero: 0.0, none: 0})")
            assertTrue(runCatching { store.rows("MATCH (n:T) RETURN toString(n.d / n.zero) AS r") }.exceptionOrNull()?.message?.contains("a part of NaN") == true)
            // Written, it fails too, and writes nothing.
            listOf("MATCH (n:T) SET n.e = n.d / n.zero", "MATCH (n:T) CREATE (:W {d: n.d * (0.0 / 0.0)})", "MATCH (n:T) SET n += {e: duration('P1D') / 0.0}").forEach { cypher ->
                assertTrue(runCatching { store.rows(cypher) }.exceptionOrNull()?.message?.contains("a part of NaN") == true, cypher)
            }
            assertEquals(listOf("0"), store.rows("MATCH (n) WHERE n:W OR n.e IS NOT NULL RETURN count(n) AS c"))
            // Months that aren't 0 are an infinity: past a Long.
            listOf("RETURN duration('P1Y') / \$k AS r" to 0.0, "RETURN duration('P1Y') * \$k AS r" to Double.POSITIVE_INFINITY, "MATCH (n:T) RETURN n.y / n.zero AS r" to null).forEach { (cypher, k) ->
                val failure = runCatching { store.rows(cypher, if (k == null) emptyMap() else mapOf("k" to k)) }.exceptionOrNull()
                assertTrue(failure?.message?.contains(Temporals.PAST_LONG) == true, "$cypher, $k: $failure")
            }
            listOf("RETURN duration('P1D') / \$k AS r" to mapOf("k" to 0L), "MATCH (n:T) RETURN n.d / n.none AS r" to emptyMap()).forEach { (cypher, parameters) ->
                val failure = runCatching { store.rows(cypher, parameters) }.exceptionOrNull()
                assertTrue(failure?.message?.contains("/ by zero") == true, "$cypher: $failure")
            }
        }
    }

    @Test
    fun `times a number, the SQL tests whether it is whole as the statement runs, so a number read from the store is scaled as Neo4j scales it`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val sql = compiler.compile("RETURN duration('P1M') * \$k AS r", mapOf("k" to 2L)).sql
            assertTrue("CASE WHEN (" in sql && "THEN (" in sql, "${compiler::class.simpleName}:\n$sql")
        }
        // The function each keeps for a value read from the store is the inline SQL: it scales in doubles too.
        assertTrue("CAST(2629746000000000 AS double precision)" in TemporalArithmeticFunction.postgres("g"))
        assertTrue("2629746000000000d" in TemporalArithmeticFunction.oracle("g"))
    }

    @Test
    fun `Oracle makes a whole double a NUMBER by halves at 2^32, exactly past the 17 digits its cast keeps`() {
        val sql = OracleCypherCompiler("g").compile("RETURN duration('P1M') / \$k AS r", mapOf("k" to 2.5)).sql
        // Each part whole: past the NaN and past-a-Long tests, by its halves, never the double cast whole.
        assertTrue(Regex("""THEN -9223372036854775808 ELSE CAST\(FLOOR\(.+? / 4294967296\) AS NUMBER\) \* 4294967296 \+ CAST\(""").containsMatchIn(sql), sql)
        assertFalse(Regex("""THEN -9223372036854775808 ELSE CAST\((?!FLOOR)""").containsMatchIn(sql), sql)
        assertTrue("CAST(FLOOR(" in TemporalArithmeticFunction.oracle("g"))
        // The split's arithmetic in IEEE doubles, SQLite's, as Oracle's BINARY_DOUBLE works it, and its halves put together
        // exactly, as NUMBER puts them, here as SQLite's 64-bit INTEGER: every whole double from -2^63 up to 2^63, 2^60 and 2^62
        // among them, which `CAST` made 1152921504606847000 and 4611686018427387900 (#254).
        val random = java.util.Random(254)
        val doubles = listOf(
            0.0, 1.0, -1.0, 4294967296.0, -4294967297.0, 9007199254740994.0, 1152921504606846976.0, 4611686018427387904.0, -4611686018427387904.0,
            Math.nextDown(9.223372036854775807E18), -9.223372036854775807E18, -Math.nextDown(9.223372036854775807E18),
        ) + List(2000) { random.nextLong().toDouble() } + List(2000) { (random.nextLong() shr random.nextInt(63)).toDouble() }
        connection.prepareStatement("SELECT ${OracleSql.wholeNumber("?1").replace("AS NUMBER)", "AS INTEGER)")}, typeof(${OracleSql.wholeNumber("?1").replace("AS NUMBER)", "AS INTEGER)")})").use { s ->
            doubles.forEach { d ->
                s.setDouble(1, d)
                val (whole, type) = s.executeQuery().use { r -> r.next(); r.getString(1) to r.getString(2) }
                assertEquals(java.math.BigDecimal(d).toBigIntegerExact().toString() to "integer", whole to type, "$d")
            }
        }
    }

    @Test
    fun `the function each store keeps reads a number it is given as a statement given NaN or an infinity reads one`() {
        // Postgres reads the numbers that stand for NaN and the infinities as numeric's, which float8 keeps, not as numbers out of
        // its range; on either side of a times, as either is the number.
        val postgres = TemporalArithmeticFunction.postgres("g")
        listOf("cy_x", "cy_y").forEach { side ->
            assertTrue("WHEN CAST($side AS jsonb) = to_jsonb(2e309 + 0.5) THEN ''NaN''::numeric WHEN CAST($side AS jsonb) >= ''1e309''::jsonb THEN ''Infinity''::numeric" in postgres, side)
        }
        // Oracle gives the body each side as extended JSON, which it reads as such, so a double stays a double: 0.0 is no
        // integer zero, and NaN and the infinities are no null.
        val oracle = TemporalArithmeticFunction.oracle("g")
        assertTrue("JSON(JSON_SERIALIZE(cy_y EXTENDED) EXTENDED)" in oracle && "JSON(JSON_SERIALIZE(cy_x EXTENDED) EXTENDED)" in oracle)
        assertFalse(Regex("""JSON_SERIALIZE\(cy_[xy]\)""").containsMatchIn(oracle))
    }

    @Test
    fun `read from the store, a duration scaled by a float zero, NaN or an infinity, and past 17 digits, gives Neo4j's answer on SQLite`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {d: duration('P1D'), m: duration('P1M'), z: 0.0, w: 2.0, big: duration({seconds: 1152921504606846977})})")
            // A part of NaN fails, as Neo4j 2026.11.0 fails it, where 2026.10.1 gave PT0S (#899); divided by an infinity, PT0S.
            listOf(
                "MATCH (n:T) RETURN toString(n.d / n.z) AS r" to emptyMap(), "MATCH (n:T) RETURN toString(n.d / 0.0) AS r" to emptyMap(),
                "MATCH (n:T) RETURN toString(n.d / \$x) AS r" to mapOf("x" to 0.0), "MATCH (n:T) RETURN toString(n.d * \$x) AS r" to mapOf("x" to Double.NaN),
                "MATCH (n:T) RETURN toString(n.d * (0.0 / 0.0)) AS r" to emptyMap(),
            ).forEach { (cypher, parameters) ->
                val failure = runCatching { store.rows(cypher, parameters) }.exceptionOrNull()
                assertTrue(failure?.message?.contains("${Temporals.PAST_LONG} a duration scaled to a part of NaN") == true, "$cypher $parameters: $failure")
            }
            assertEquals(listOf("\"PT0S\""), store.rows("MATCH (n:T) RETURN toString(n.d / \$x) AS r", mapOf("x" to Double.POSITIVE_INFINITY)))
            assertEquals(listOf("\"PT320255973501901H56M16S\""), store.rows("MATCH (n:T) RETURN toString(n.big * 1.0) AS r"))
            assertEquals(listOf("\"PT1281023894007607H45M4S\""), store.rows("RETURN toString(duration({seconds: 4611686018427387903}) / 1) AS r"))
            val failure = runCatching { store.rows("MATCH (n:T) RETURN toString(n.m * \$x) AS r", mapOf("x" to Double.POSITIVE_INFINITY)) }.exceptionOrNull()
            assertTrue(failure?.message?.contains(Temporals.PAST_LONG) == true, "$failure")
            // The infinities stored, which SQLite holds, on either side, as the spec's steps of them stored on Oracle: a day times
            // either has NaN months, which fail, as NaN given beside a month does (Neo4j 2026.11.0; 2026.10.1 gave PT0S, #899); a
            // day divided by one is PT0S; a month times one passes a Long.
            store.run("CREATE (:I {d: duration('P1D'), m: duration('P1M'), inf: 1.0 / 0.0, ninf: -1.0 / 0.0})")
            listOf("n.d * n.inf", "n.d * n.ninf", "n.ninf * n.d", "n.m * \$x").forEach { scaled ->
                val failure = runCatching { store.rows("MATCH (n:I) RETURN toString($scaled) AS r", mapOf("x" to Double.NaN)) }.exceptionOrNull()
                assertTrue(failure?.message?.contains("a duration scaled to a part of NaN") == true, "$scaled: $failure")
            }
            assertEquals(listOf("\"PT0S\""), store.rows("MATCH (n:I) RETURN toString(n.d / n.inf) AS r"))
            listOf("n.m * n.inf", "n.ninf * n.m").forEach { scaled ->
                val past = runCatching { store.rows("MATCH (n:I) RETURN toString($scaled) AS r") }.exceptionOrNull()
                assertTrue(past?.message?.contains(Temporals.PAST_LONG) == true, "$scaled: $past")
            }
        }
    }

    @Test
    fun `the spec's steps of a duration scaled give Neo4j's rows on SQLite, written in the statement and read from the store`() {
        val names = listOf("A duration multiplied or divided by a number, as Neo4j works it out", "A duration divided, and its seconds written")
        val spec = CypherSpec.load("temporal.yaml")
        val checked = names.sumOf { name ->
            val case = spec.cases.single { it.name == name }
            SqliteStore().use { store ->
                case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
                    // NaN and the infinities, which the spec writes as `{$float: …}`.
                    val parameters = step.parameters.mapValues { (_, v) -> if (v is Map<*, *> && v.containsKey("\$float")) (v["\$float"] as String).toDouble() else v }
                    if (step.error != null) {
                        assertTrue(runCatching { store.rows(step.cypher, parameters) }.isFailure, step.cypher)
                    } else {
                        val rows = store.rows(step.cypher, parameters)
                        if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, "$name: ${step.cypher}")
                    }
                }.size
            }
        }
        assertTrue(checked >= 25, "$checked")
    }

    /** The duration of the Cypher [duration], a call of `duration`, as the statement makes it: its canonical text. */
    private fun canonical(duration: String): String = CypherJson.readTree(value("RETURN $duration AS r"))[ValueLayout.TEXT]!!.textValue()!!

    /** The duration text [text] as Neo4j holds it: whole months, days, whole seconds, floored, and nanoseconds of the second. */
    private fun held(text: String): List<Long> {
        val (m, d, s) = Temporals.durationParts(text)
        val whole = s.roundToDigitPositionAfterDecimalPoint(0, com.ionspin.kotlin.bignum.decimal.RoundingMode.FLOOR)
        return listOf(m, d, whole, (s - whole) * BigDecimal.fromInt(1000000000)).map { it.longValue(exactRequired = true) }
    }

    /** The months, days and seconds of the duration [json], a tag or its text, as JSON. */
    private fun parts(json: String): Triple<BigDecimal, BigDecimal, BigDecimal> {
        val node = CypherJson.readTree(json)
        val text = if (node.isTextual) node.textValue()!! else node[ValueLayout.TEXT]!!.textValue()!!
        return Temporals.durationParts(text).let { (m, d, s) -> Triple(m, d, s) }
    }

    /** What the statement [cypher] gives on SQLite, its one value as JSON text. */
    private fun value(cypher: String): String {
        val compiled = SqliteCypherCompiler("g").compile(cypher, emptyMap())
        return connection.createStatement().use { s -> s.executeQuery(compiled.sql).use { r -> r.next(); r.getString(1) } }
    }

    /** The host function of [op], [x] and [y], each a text, a SQL number ([Long] or [Double]), or null. */
    private fun call(op: String, x: Any?, y: Any?): String? =
        connection.prepareStatement("SELECT ${TemporalArithmeticFunction.HOST}(?, ?, ?)").use { s ->
            s.setString(1, op); s.setObject(2, x); s.setObject(3, y)
            s.executeQuery().use { r -> r.next(); r.getString(1) }
        }

    private companion object {
        val STATEMENT = Regex("""RETURN (duration\(.*\)) ([*/]) (\S+) AS r""")
        val ISO_DURATION = Regex("""P(-?\d+)M(-?\d+)DT(-?\d+(?:\.\d+)?)S""")
        val NANO: BigDecimal = BigDecimal.parseString("0.000000001")
    }
}
