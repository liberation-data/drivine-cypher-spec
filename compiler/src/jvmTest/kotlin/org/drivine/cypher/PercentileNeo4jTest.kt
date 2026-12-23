package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PercentileSql
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.spec.CypherSpec
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.sql.Connection
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * percentileDisc() and percentileCont() give what Neo4j gives, on every SQL store (drivine-cypher-spec#741, #742, #782, #783,
 * #784). Postgres's and Oracle's own `percentile_disc` and `percentile_cont` picked and interpolated otherwise, and SQLite had
 * none. Now each store gathers a group's values as `collect()` does, orders them by their doubles, and picks or interpolates
 * as Neo4j's `PercentileDiscFunction` and `PercentileContFunction` do, in doubles.
 *
 * Each case of `percentile/neo4j.tsv` was measured on Neo4j 2026.11, a percentile of NaN on 2026.11.0 (#899). Each is run on SQLite, whose statement calls the host
 * function `drivine_percentile`, and its rows compared with Neo4j's, each value's kind too, an integer apart from a float (#742).
 * Postgres and Oracle aren't run here: the doubles their SQL works out ([PercentileSql]) are worked out by SQLite's own IEEE
 * doubles, as those stores' are, and what their SQL is made of is checked.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PercentileNeo4jTest {

    private val connection: Connection = SqliteHost.connection()

    @AfterAll
    fun close() = connection.close()

    /** A case: its id, the statement, Neo4j's answer and whether Neo4j refuses it as it plans the statement (EXPLAIN fails). */
    private class Case(val id: String, val cypher: String, val neo4j: String, val planRefused: Boolean) {
        val fails get() = neo4j.startsWith("FAIL")
        override fun toString() = "$id: $cypher"
    }

    private val cases: List<Case> = javaClass.getResource("/percentile/neo4j.tsv")!!.readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val (id, cypher, neo4j, explain) = line.split('\t')
            Case(id, cypher, neo4j, explain.startsWith("explain=FAIL"))
        }

    /** The parameters bound for each case, as they were on Neo4j. */
    private val bound = mapOf("w" to 0.5, "z" to 0.0, "n" to null, "z2" to 1.5, "one" to 1L, "nan" to Double.NaN, "t" to "0.5", "b" to true)

    /**
     * Where SQLite gives other than Neo4j, by design, each named: what SQLite gives, or that it refuses.
     * - A percentile read from a variable is refused as the statement compiles, where Neo4j takes the first row's, and gives
     *   null over none (drivine-cypher-spec#789).
     * - No SQL store holds a negative zero (drivine4j#552): -0.0 is 0.0, written or worked out.
     */
    private val differs = mapOf(
        "p-row" to "refused: percentileCont() takes its percentile as a literal, a parameter or an expression of them, not from a variable or a subquery, which Neo4j reads at the first row: that is not compiled to SQL yet (drivine-cypher-spec#789).",
        "p-row-empty" to "refused: percentileCont() takes its percentile as a literal, a parameter or an expression of them, not from a variable or a subquery, which Neo4j reads at the first row: that is not compiled to SQL yet (drivine-cypher-spec#789).",
        "negzero" to "[[0.0, 0.0]]",
    )

    @Test
    fun `each case measured on Neo4j is read`() {
        assertEquals(86, cases.size)
        assertEquals(cases.size, cases.map { it.id }.toSet().size)
        assertTrue(differs.keys.all { id -> cases.any { it.id == id } })
    }

    @Test
    fun `each case gives Neo4j's rows on SQLite, each value of its kind, or fails where Neo4j fails, as it compiles where Neo4j refuses it as it plans`() {
        val wrong = cases.mapNotNull { case ->
            val got = sqlite(case)
            val want = differs[case.id] ?: when {
                !case.fails -> case.neo4j.removePrefix("OK rows=").substringAfter(' ')
                case.planRefused -> "refused"
                else -> "fails"
            }
            val same = got == want || (want == "refused" && got.startsWith("refused: ")) || (want == "fails" && got.startsWith("fails: "))
            if (same) null else "$case\n  Neo4j ${case.neo4j}\n  SQLite $got"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} of ${cases.size} differ:\n${wrong.joinToString("\n")}")
    }

    @Test
    fun `a refusal names why, as Neo4j refuses it`() {
        val refusals = cases.filter { it.planRefused }.associate { it.id to sqlite(it) }
        assertEquals("refused: percentileDisc() takes a percentile from 0.0 to 1.0, not 1.5, as in Neo4j.", refusals["p-out"])
        assertEquals("refused: percentileCont() takes a percentile from 0.0 to 1.0, not -0.1, as in Neo4j.", refusals["p-neg"])
        assertEquals("refused: percentileCont() takes a percentile from 0.0 to 1.0, not null, as in Neo4j.", refusals["p-null"])
        assertEquals("refused: percentileDisc() takes a number, not a text, as in Neo4j.", refusals["text"])
        assertEquals("refused: percentileDisc() takes a number, not a text, as in Neo4j.", refusals["p-text"])
        assertEquals("refused: percentileDisc() takes a number, not a list, as in Neo4j.", refusals["list-arg"])
        assertEquals("refused: percentileDisc() takes a number, not a truth value, as in Neo4j.", refusals["bool-arg"])
        assertTrue(refusals["temporal"]!!.startsWith("refused: percentileDisc() takes a number, not a date"), refusals["temporal"])
        // A percentile given as a text or a truth value, over no rows too.
        assertEquals("refused: percentileDisc() takes a number, not a text, as in Neo4j.", refusals["p-param-text"])
        assertEquals("refused: percentileDisc() takes a number, not a text, as in Neo4j.", refusals["p-param-text-empty"])
        assertEquals("refused: percentileDisc() takes a number, not a truth value, as in Neo4j.", refusals["p-param-bool"])
        assertEquals("refused: percentileDisc() takes a number, not a truth value, as in Neo4j.", refusals["p-param-bool-empty"])
    }

    @Test
    fun `a value read from the store that is no number, and a percentile given null or out of range, fail as a row is read, and over no row give null`() {
        val failures = cases.filter { it.fails && !it.planRefused && it.id !in differs }.associate { it.id to sqlite(it) }
        assertEquals(setOf("stored-mixed", "stored-mixed-cont", "p-param-null", "p-param-out", "p-param-nan", "p-param-nan-cont", "p-nan"), failures.keys)
        // NaN, given or worked out, as Neo4j 2026.11.0 fails it (#899).
        listOf("p-param-nan" to "percentileDisc", "p-param-nan-cont" to "percentileCont", "p-nan" to "percentileDisc").forEach { (id, name) ->
            assertTrue(failures[id]!!.contains("$name() takes a percentile from 0.0 to 1.0, not NaN, as in Neo4j"), failures[id])
        }
        assertTrue(failures["stored-mixed"]!!.contains("percentileDisc() takes integers and floats alone, as in Neo4j: \"a\""), failures["stored-mixed"])
        assertTrue(failures["stored-mixed-cont"]!!.contains("percentileCont() takes integers and floats alone, as in Neo4j"), failures["stored-mixed-cont"])
        assertTrue(failures["p-param-null"]!!.contains("percentileDisc() takes a percentile from 0.0 to 1.0, not null, as in Neo4j"), failures["p-param-null"])
        assertTrue(failures["p-param-out"]!!.contains("percentileDisc() takes a percentile from 0.0 to 1.0, as in Neo4j"), failures["p-param-out"])
        SqliteStore().use { store ->
            assertEquals(listOf(listOf("null")), store.table("UNWIND [] AS x RETURN percentileDisc(x, \$n) AS r", mapOf("n" to null)))
            assertEquals(listOf(listOf("[null,null]")), store.table("UNWIND [null] AS x RETURN percentileDisc(x, \$n) AS r, percentileCont(x, 0.5) AS c", mapOf("n" to null)))
            assertEquals(listOf(listOf("[null,null]")), store.table("UNWIND [] AS x RETURN percentileDisc(x, \$p) AS d, percentileCont(x, \$q) AS c", mapOf("p" to 1.5, "q" to -1L)))
            store.run("CREATE (:Q {v: 'a'})")
            assertEquals(listOf(listOf("null")), store.table("MATCH (q:Q) WHERE q.v = 'b' RETURN percentileCont(q.v, 0.5) AS r"))
        }
    }

    @Test
    fun `a percentile worked out of constants is tested as the statement runs, out of range failing`() {
        SqliteStore().use { store ->
            assertEquals(listOf(listOf("2")), store.table("UNWIND [1, 2, 3, 4] AS x RETURN percentileDisc(x, \$a + \$b) AS r", mapOf("a" to 0.25, "b" to 0.25)))
            val failure = runCatching { store.table("UNWIND [1, 2] AS x RETURN percentileCont(x, \$a + \$b) AS r", mapOf("a" to 1.0, "b" to 0.5)) }.exceptionOrNull()
            assertTrue(failure?.message?.contains("percentileCont() takes a percentile from 0.0 to 1.0, as in Neo4j") == true, "$failure")
        }
    }

    @Test
    fun `grouped, beside other aggregates, ordered by and read past a WITH, as Neo4j gives them`() {
        SqliteStore().use { store ->
            store.run("CREATE (:G {k: 'a', v: 1}), (:G {k: 'a', v: 2}), (:G {k: 'a', v: 4}), (:G {k: 'b', v: 10}), (:G {k: 'b', v: 10.0}), (:G {k: 'b', v: 30})")
            assertEquals(
                // b's 10 and 10.0 are equal, kept in the order they came: the second is the float.
                listOf(listOf("[\"a\",3,2,1.5,1]"), listOf("[\"b\",3,10.0,10.0,10]")),
                store.table("MATCH (g:G) RETURN g.k AS k, count(*) AS c, percentileDisc(g.v, 0.5) AS d, percentileCont(g.v, 0.25) AS q, percentileCont(DISTINCT g.v, 0.0) AS z ORDER BY k"),
            )
            assertEquals(listOf(listOf("[\"b\",3]"), listOf("[\"a\",3]")), store.table("MATCH (g:G) RETURN g.k AS k, count(*) AS c ORDER BY percentileCont(g.v, 0.5) DESC"))
            assertEquals(listOf(listOf("4")), store.table("MATCH (g:G) WHERE g.k = 'a' WITH percentileDisc(g.v, 0.5) AS m RETURN m * 2 AS r"))
        }
    }

    @Test
    fun `the doubles of the inline SQL of Postgres and Oracle, worked out in a store's IEEE doubles, pick and interpolate as Neo4j does`() {
        val checked = cases.filter { !it.fails && it.id !in differs }.flatMap { case ->
            val values = unwound(case.cypher) ?: return@flatMap emptyList()
            val want = rowValues(case.neo4j)
            val calls = CALL.findAll(case.cypher.substringAfter(" RETURN ")).toList()
            // A row of the percentiles alone, each its own value.
            if (calls.size != want.size) return@flatMap emptyList()
            calls.mapIndexedNotNull { i, call ->
                val (function, distinct, argument, percentile) = call.destructured
                // Only a percentile of the value unwound as it is, at a number written or given: the rest the SQLite run checks.
                if (argument != "x") return@mapIndexedNotNull null
                val given = percentile.toDoubleOrNull() ?: (bound[percentile.removePrefix("$")] as? Number)?.toDouble() ?: return@mapIndexedNotNull null
                // NaN fails, as Neo4j 2026.11.0 fails it (#899): no row to pick from.
                if (given.isNaN()) return@mapIndexedNotNull null
                val p = given
                val kept = values.filterNotNull().let { if (distinct.isEmpty()) it else it.distinctBy { v -> v.toDouble() } }
                if (kept.isEmpty()) return@mapIndexedNotNull null
                // As Postgres and Oracle order them, by their doubles, NaN last, then in the order they came.
                val sorted = kept.sortedWith { a, b -> a.toDouble().compareTo(b.toDouble()) }
                // SQLite's REAL holds no NaN: a case that interpolates one, or works one out (-Infinity and Infinity), is left to the SQLite run.
                if ((sorted.any { it.toDouble().isNaN() } || want[i] == "NaN") && function == "Cont") return@mapIndexedNotNull null
                val got = if (function == "Disc") show(sorted[place(PercentileSql.discPlace("?1", "?2"), p, sorted.size)]) else cont(sorted, p)
                Triple(case, want[i], got)
            }
        }
        val wrong = checked.filter { (_, want, got) -> want != got }.map { (case, want, got) -> "$case: Neo4j $want, inline $got" }
        assertTrue(wrong.isEmpty(), "${wrong.size} of ${checked.size} differ:\n${wrong.joinToString("\n")}")
        assertTrue(checked.size >= 40, "${checked.size}")
    }

    @Test
    fun `the interpolation's last digit is Neo4j's, where in decimals, or as lo plus the step, it was not`() {
        // [1, 1, 1, 5, 5] at 0.6: place 2.4 between 1 and 5.
        assertEquals("2.5999999999999996", show(interpolated(1.0, 5.0, 0.6, 5)))
        // 1..100 at 0.07: place 6.93 between 7 and 8.
        assertEquals("7.930000000000001", show(interpolated(7.0, 8.0, 0.07, 100)))
        // The doubles nearest 2^53 + 1 and 2^53 + 3, halved each and added.
        assertEquals("9.007199254740994E15", show(interpolated(9007199254740993L.toDouble(), 9007199254740995L.toDouble(), 0.5, 2)))
        assertEquals("Infinity", show(interpolated(1.0, Double.POSITIVE_INFINITY, 0.5, 2)))
    }

    @Test
    fun `Postgres's interpolation, which no product that rounds to 0 fails, gives IEEE's doubles, as Java's do`() {
        // The decimals of the powers of two read as them exactly, here as on Postgres.
        connection.prepareStatement("SELECT ${PercentileSql.SMALL}, ${PercentileSql.SCALE}, ${PercentileSql.ONE_SCALED}, ${PercentileSql.BOTH_SCALED}").use { s ->
            s.executeQuery().use { r ->
                r.next()
                assertEquals(listOf(-300, 700, -375, 325).map { Math.scalb(1.0, it) }, (1..4).map { r.getDouble(it) })
            }
        }
        // The measured last digits, the subnormals and a double's ends, as Neo4j gives them.
        val measured = listOf(
            Triple(1.0, 2.0, 0.1 to 10) to "1.9", Triple(3.0, 4.0, 0.33 to 10) to "3.97", Triple(9.0, 10.0, 0.99 to 10) to "9.91",
            Triple(1.0, 5.0, 0.6 to 5) to "2.5999999999999996", Triple(7.0, 8.0, 0.07 to 100) to "7.930000000000001",
            Triple(9007199254740993.0, 9007199254740995.0, 0.5 to 2) to "9.007199254740994E15",
            Triple(Double.MIN_VALUE, 2 * Double.MIN_VALUE, 0.5 to 2) to "4.9E-324", Triple(Double.MIN_VALUE, 2 * Double.MIN_VALUE, 0.3 to 2) to "9.9E-324",
            Triple(0.0, Double.MIN_VALUE, 0.5 to 2) to "0.0", Triple(Double.MAX_VALUE, Double.MAX_VALUE, 0.3 to 2) to "1.7976931348623155E308",
            Triple(-Double.MAX_VALUE, Double.MAX_VALUE, 0.5 to 2) to "0.0",
        )
        measured.forEach { (values, want) ->
            val (lo, hi, at) = values
            assertEquals(want, show(interpolatedExactly(lo, hi, at.first, at.second)), "$values")
        }
        // Products near 2^-1075, each side of it and on it, of subnormals and of the smallest normals, and of a tiny place.
        val random = java.util.Random(741)
        val xs = (1..24).map { it * Double.MIN_VALUE } + (1..200).map { Double.MIN_VALUE * (1 + random.nextInt(1 shl 30)) } +
            listOf(Math.scalb(1.0, -1022), Math.scalb(1.5, -1000), Math.scalb(1.0, -537), Math.scalb(1.0, -300), Math.scalb(1.3, -301), 0.5, 1.0)
        val pairs = xs.flatMap { x ->
            val half = Math.scalb(1.0, -1075) / x
            val ys = listOf(0.5, 0.25, 0.3, 0.7, 1.0 / 3, Double.MIN_VALUE, random.nextDouble(), random.nextDouble() * 1e-300) +
                (if (half > 0 && half <= 1) listOf(half, Math.nextUp(half), Math.nextDown(half)) else emptyList())
            ys.flatMap { y -> listOf(x to y, -x to y, y to x) }
        }.filter { (_, y) -> y in 0.0..1.0 }
        val wrong = pairs.mapNotNull { (x, y) ->
            val ieee = x * y
            val underflows = x != 0.0 && y != 0.0 && ieee == 0.0
            val got = connection.prepareStatement("SELECT ${PercentileSql.underflows("?1", "?2")}, ${PercentileSql.product("?1", "?2")}").use { s ->
                s.setDouble(1, x)
                s.setDouble(2, y)
                s.executeQuery().use { r -> r.next(); (r.getInt(1) == 1) to r.getDouble(2) }
            }
            if (got == (underflows to ieee + 0.0)) null else "$x * $y: IEEE $ieee, underflows $underflows; got $got"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} of ${pairs.size}:\n${wrong.take(20).joinToString("\n")}")
        assertTrue(pairs.count { (x, y) -> x != 0.0 && x * y == 0.0 } > 100)
    }

    @Test
    fun `Postgres gathers the values in float8's order and picks by place, with no percentile_cont of its own`() {
        val sql = PostgresCypherCompiler("g").compile("UNWIND [1, 2, 3] AS x RETURN percentileCont(x, 0.4) AS c, percentileDisc(DISTINCT x, 0.4) AS d", emptyMap()).sql
        assertFalse("percentile_cont" in sql || "percentile_disc" in sql, sql)
        assertTrue("jsonb_agg(pct_e.item ORDER BY CAST(" in sql && " AS double precision), pct_e.item_no)" in sql, sql)
        assertTrue("(pct_q.s -> CAST(FLOOR((pct_q.p * (pct_q.n - 1))) AS integer))" in sql, sql)
        assertTrue("CEIL((pct_q.p * (pct_q.n - 1))) - (pct_q.p * (pct_q.n - 1)) AS a" in sql, sql)
        // Each product guarded, as float8's * fails one that rounds to 0.
        assertTrue("CASE WHEN CASE WHEN pct_v.lo = 0 OR pct_v.a = 0 OR " in sql, sql)
        // The double interpolated, written by its text, every digit kept.
        assertTrue(Regex("""trim_scale\(CAST\(CAST\(\(.+ AS text\) AS numeric\)\) \+ 0\.0""").containsMatchIn(sql), sql)
        // A percentile written in range is tested as the statement compiles, not as it runs.
        assertFalse("takes a percentile from 0.0 to 1.0" in sql, sql)
        val given = PostgresCypherCompiler("g").compile("UNWIND [1, 2, 3] AS x RETURN percentileDisc(x, \$p) AS d", mapOf("p" to null)).sql
        assertTrue("percentileDisc() takes a percentile from 0.0 to 1.0, not null, as in Neo4j:" in given, given)
    }

    @Test
    fun `Oracle gathers them in BINARY_DOUBLE's order and picks by place, with no PERCENTILE_DISC of its own`() {
        val sql = OracleCypherCompiler("g").compile("UNWIND [1, 2, 3] AS x RETURN percentileCont(x, 0.4) AS c, percentileDisc(x, 0.1) AS d", emptyMap()).sql
        assertFalse("percentile_cont" in sql.lowercase() || "percentile_disc" in sql.lowercase(), sql)
        assertTrue("JSON_ARRAYAGG(pct_e.item ORDER BY JSON_VALUE(pct_e.item, '\$?(@.type() != \"string\")' RETURNING BINARY_DOUBLE), pct_e.item_no RETURNING JSON)" in sql, sql)
        assertTrue("JSON_QUERY(pct_q.s, '\$[\$i]' PASSING CAST(" in sql, sql)
        assertTrue("JSON_SCALAR((JSON_VALUE(JSON_QUERY(pct_q.s" in sql, sql)
    }

    @Test
    fun `a percentile of NaN fails beside a value on every SQL store, as Neo4j 2026_11_0 fails it, and over none is null`() {
        // Neo4j 2026.10.1 cast its places to int, NaN to 0, and picked the first value (#899).
        val failing = listOf(
            "UNWIND [3, 1, 2] AS x RETURN percentileDisc(x, \$p) AS d", "UNWIND [3, 1, 2] AS x RETURN percentileCont(x, \$p) AS c",
            "UNWIND [1, 2, 3] AS x RETURN percentileDisc(x, 0.0 / 0.0) AS d", "UNWIND [1, 2, 3] AS x RETURN percentileCont(x, \$p * 0.5) AS c",
            // Within a CALL subquery, and grouped by a key in a WITH.
            "CALL { UNWIND [3, 1, 2] AS x RETURN percentileDisc(x, \$p) AS d } RETURN d",
            "UNWIND [3, 1, 2] AS x WITH x % 2 AS k, percentileCont(x, \$p) AS c RETURN k, c",
        )
        SqliteStore().use { store ->
            failing.forEach { cypher ->
                val got = store.run(cypher, mapOf("p" to Double.NaN))
                assertTrue("takes a percentile from 0.0 to 1.0, not NaN, as in Neo4j" in got, "$cypher: $got")
            }
            listOf("UNWIND [] AS x RETURN percentileDisc(x, \$p) AS d", "UNWIND [null] AS x RETURN percentileCont(x, \$p) AS c").forEach { cypher ->
                assertEquals("[null]", store.run(cypher, mapOf("p" to Double.NaN)), cypher)
            }
        }
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            failing.forEach { cypher ->
                val sql = compiler.compile(cypher, mapOf("p" to Double.NaN)).sql
                assertTrue("not NaN, as in Neo4j:" in sql, "${compiler::class.simpleName}: $cypher:\n$sql")
            }
        }
    }

    @Test
    fun `beside collect(), filtered past a WITH, and over OPTIONAL MATCH's nulls, on every SQL store`() {
        val statements = listOf(
            "UNWIND [3, 1, 2] AS x RETURN collect(x) AS l, percentileDisc(x, 0.5) AS d, percentileCont(x, 0.25) AS c, max(x) AS m",
            "UNWIND [3, 1, 2] AS x WITH percentileDisc(x, 0.5) AS d WHERE d > 1 RETURN d",
            "OPTIONAL MATCH (n:Nothing) RETURN percentileDisc(n.v, 0.5) AS d, percentileCont(n.v, \$p) AS c, collect(n.v) AS l",
        )
        SqliteStore().use { store ->
            assertEquals(listOf(listOf("[[3,1,2],2,1.5,3]")), store.table(statements[0]))
            assertEquals(listOf(listOf("2")), store.table(statements[1]))
            assertEquals(listOf(listOf("[null,null,[]]")), store.table(statements[2], mapOf("p" to Double.NaN)))
        }
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            statements.forEach { compiler.compile(it, mapOf("p" to Double.NaN)) }
        }
    }

    @Test
    fun `in a CALL subquery, beside a pattern comprehension or COUNT, and grouped by a list or a map, of two values, nulls passed by`() {
        SqliteStore().use { store ->
            store.run("CREATE (:G {k: 'a', v: 1, w: 1.0}), (:G {k: 'a', v: 2, w: 3}), (:G {k: 'b', v: 10}), (:G {k: 'b', v: 30, w: 5})")
            assertEquals(
                listOf(listOf("[\"a\",1.5]"), listOf("[\"a\",1.5]"), listOf("[\"b\",20.0]"), listOf("[\"b\",20.0]")),
                store.table("MATCH (g:G) CALL (g) { MATCH (h:G) WHERE h.k = g.k RETURN percentileCont(h.v, 0.5) AS d } RETURN g.k AS k, d ORDER BY k, d"),
            )
            assertEquals(listOf(listOf("2.5")), store.table("CALL { UNWIND [1, 2, 3, 4] AS x RETURN percentileCont(x, 0.5) AS d } RETURN d"))
            assertEquals(listOf(listOf("[\"a\",[],1]"), listOf("[\"b\",[],10]")), store.table("MATCH (g:G) RETURN g.k AS k, [(g)-->(h) | h.v] AS l, percentileDisc(g.v, 0.5) AS d ORDER BY k"))
            assertEquals(listOf(listOf("[3,2]")), store.table("MATCH (g:G) RETURN COUNT { MATCH (h:G) WHERE h.v > 1 } AS c, percentileDisc(g.v, 0.5) AS d"))
            // b's w is 5 alone, the other passed by: an integer, as it is.
            assertEquals(
                listOf(listOf("[[\"a\"],1,1.0,2.0]"), listOf("[[\"b\"],10,5,5]")),
                store.table("MATCH (g:G) RETURN [g.k] AS k, percentileDisc(g.v, 0.5) AS d, percentileDisc(g.w, 0.5) AS e, percentileCont(g.w, 0.5) AS c ORDER BY k"),
            )
            assertEquals(
                listOf(listOf("[{\"k\":\"a\"},1.5,2.0]"), listOf("[{\"k\":\"b\"},20.0,5]")),
                store.table("MATCH (g:G) RETURN {k: g.k} AS k, percentileCont(g.v, 0.5) AS d, percentileCont(g.w, 0.5) AS c ORDER BY k.k"),
            )
        }
    }

    @Test
    fun `DISTINCT keeps each value once, 1 and 1_0 as one, as Neo4j does`() {
        SqliteStore().use { store ->
            assertEquals(listOf(listOf("[1,3.0]")), store.table("UNWIND [1, 1.0, 1, 5, 5] AS x RETURN percentileDisc(DISTINCT x, 0.5) AS d, percentileCont(DISTINCT x, 0.5) AS c"))
        }
    }

    @Test
    fun `after a DISTINCT, numbers equal as doubles are still picked in the order they came, as int-float-tie is`() {
        // The DISTINCT's rows are read in their order, as collect() reads them: 2 before 2.0, so the median is the integer 2.
        SqliteStore().use { store ->
            assertEquals(
                listOf(listOf("[2,2.0]")),
                store.table("UNWIND [2, 2.0, 1] AS x WITH DISTINCT x, toString(x) AS s RETURN percentileDisc(x, 0.5) AS a, percentileDisc(x, 1.0) AS b"),
            )
        }
    }

    @Test
    fun `the spec's percentile cases give Neo4j's rows on SQLite, each value of its kind, and fail where they say`() {
        val names = setOf(
            "Percentiles", "Percentiles as Neo4j orders, picks and interpolates them", "A percentile's values and its percentile, tested as the statement runs",
        )
        val spec = CypherSpec.load("queries.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        SqliteStore().use { store ->
            store.run(spec.graph!!)
            spec.tests("sqlite", before = {}) { step ->
                steps++
                store.table(step.cypher, step.parameters).map { row -> value(json.readTree(row.single())) }
            }.forEach { it.executable.execute() }
        }
        assertTrue(steps >= 40, "$steps")
    }

    @Test
    fun `the spec's percentile refusals are refused alike on every SQL store`() {
        val case = CypherSpec.load("refusals.yaml").cases.single { it.name == "percentileCont() and percentileDisc() of what Neo4j refuses as it plans the statement" }
        listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            case.steps.forEach { step ->
                val failure = runCatching { compiler.compile(step.cypher, step.parameters) }.exceptionOrNull()
                assertEquals(step.error, failure?.message, "${compiler::class.simpleName}: ${step.cypher}")
            }
        }
    }

    /** A JSON value of a row as the spec writes it: an integer a Long, NaN and the infinities as doubles, a list a list. */
    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isObject && node["\$numberDouble"] != null -> node["\$numberDouble"].asText().toDouble()
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual && node.asText() in setOf("NaN", "Infinity", "-Infinity") -> node.asText().toDouble()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> error("$node")
    }

    /** What SQLite gives for [case], as Neo4j's driver writes its rows, or why it refuses or fails. */
    private fun sqlite(case: Case): String = SqliteStore().use { store ->
        val parameters = bound.filterKeys { Regex("""\$$it\b""").containsMatchIn(case.cypher) }
        val (write, read) = case.cypher.split(" WITH 1 AS one ").let { if (it.size == 2) it[0] to it[1] else null to case.cypher }
        try {
            write?.let { store.rows(it) }
            rows(store.table(read, parameters))
        } catch (e: CompilerException) {
            "refused: ${e.message}"
        } catch (e: Exception) {
            "fails: ${e.message}"
        }
    }

    /**
     * Rows of JSON values as Neo4j's driver writes them: a row of one value as that value, of more as a list. SQLite gives a
     * row of more than one value as one JSON list of them, which is written alike.
     */
    private fun rows(table: List<List<String>>) = table.joinToString(", ", "[", "]") { row -> show(json.readTree(row.single())) }

    /** A JSON value as Java writes it: an integer's digits, a float as a double, NaN and the infinities by name, a text bare. */
    private fun show(node: JsonNode): String = when {
        node.isNull -> "null"
        node.isObject && node["\$numberDouble"] != null -> node["\$numberDouble"].asText()
        node.isIntegralNumber -> node.asText()
        node.isNumber -> node.doubleValue().toString()
        node.isTextual -> node.asText()
        node.isArray -> node.joinToString(", ", "[", "]") { show(it) }
        else -> node.toString()
    }

    private fun show(value: Number): String = if (value is Long) value.toString() else value.toDouble().toString()

    /** The values `UNWIND` gives in [cypher], where it unwinds a list of numbers written or a range: else null. */
    private fun unwound(cypher: String): List<Number?>? {
        RANGE.find(cypher)?.destructured?.let { (from, to) -> return (from.toLong()..to.toLong()).toList() }
        val list = LIST.find(cypher)?.groupValues?.get(1) ?: return null
        return list.split(", ").map { item ->
            when {
                item == "null" -> null
                item == "0.0/0.0" -> Double.NaN
                item == "1.0/0.0" -> Double.POSITIVE_INFINITY
                item == "-1.0/0.0" -> Double.NEGATIVE_INFINITY
                item.contains('.') || item.contains('e') -> item.toDouble()
                else -> item.toLongOrNull() ?: return null
            }
        }
    }

    /** The values of a row Neo4j gave, one for each percentile of the statement. */
    private fun rowValues(neo4j: String): List<String> {
        val row = neo4j.removePrefix("OK rows=1 [").removeSuffix("]")
        return (if (row.startsWith("[")) row.removePrefix("[").removeSuffix("]") else row).split(", ")
    }

    /** [PercentileSql]'s place at [p] among [n] values, worked out by SQLite's doubles. */
    private fun place(sql: String, p: Double, n: Int): Int = connection.prepareStatement("SELECT CAST($sql AS INTEGER)").use { s ->
        s.setDouble(1, p)
        s.setLong(2, n.toLong())
        s.executeQuery().use { r -> r.next(); r.getInt(1) }
    }

    /** percentileCont() as [PercentileSql] works it out, by SQLite's doubles: the value as it is where its place is whole. */
    private fun cont(sorted: List<Number>, p: Double, n: Int = sorted.size): String {
        val i = PercentileSql.contPlace("?1", "?2")
        val (last, whole) = connection.prepareStatement("SELECT ${PercentileSql.contLast("?1", "?2")}, ${PercentileSql.contWhole(i)}, CAST(FLOOR($i) AS INTEGER)").use { s ->
            s.setDouble(1, p)
            s.setLong(2, n.toLong())
            s.executeQuery().use { r -> r.next(); Triple(r.getInt(1) == 1, r.getInt(2) == 1, r.getInt(3)) }
        }.let { (last, whole, floor) -> (if (last) n - 1 else floor) to (last || whole) }
        if (whole) return show(sorted[last])
        val floor = last
        return show(interpolated(sorted[floor].toDouble(), sorted[floor + 1].toDouble(), p, n))
    }

    /** [PercentileSql.interpolatedExactly] of [lo] and [hi] at [p] among [n] values, by SQLite's doubles, as Postgres's `float8` works it out. */
    private fun interpolatedExactly(lo: Double, hi: Double, p: Double, n: Int): Double =
        connection.prepareStatement("SELECT ${PercentileSql.interpolatedExactly("?3", "?4", PercentileSql.contPlace("?1", "?2"))}").use { s ->
            s.setDouble(1, p)
            s.setLong(2, n.toLong())
            s.setDouble(3, lo)
            s.setDouble(4, hi)
            s.executeQuery().use { r -> r.next(); r.getDouble(1) }
        }

    /** [PercentileSql.interpolated] of [lo] and [hi] at [p] among [n] values, by SQLite's doubles. */
    private fun interpolated(lo: Double, hi: Double, p: Double, n: Int): Double =
        connection.prepareStatement("SELECT ${PercentileSql.interpolated("?3", "?4", PercentileSql.contPlace("?1", "?2"))}").use { s ->
            s.setDouble(1, p)
            s.setLong(2, n.toLong())
            s.setDouble(3, lo)
            s.setDouble(4, hi)
            s.executeQuery().use { r -> r.next(); r.getDouble(1) }
        }

    private companion object {
        val json = ObjectMapper()
        val RANGE = Regex("""UNWIND range\((\d+), (\d+)\) AS x """)
        val LIST = Regex("""^UNWIND \[([^\[\]]*)] AS x """)
        val CALL = Regex("""percentile(Disc|Cont)\((DISTINCT )?([^,]+), ([^)]+)\)""")
    }
}
