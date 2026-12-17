package org.drivine.cypher

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.OracleTemporalSql
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporals
import org.junit.jupiter.api.Test
import java.time.LocalDate
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `datetime.fromepoch(seconds, nanoseconds)` and `datetime.fromepochmillis(milliseconds)` make the moment at Z that long after
 * 1970-01-01T00:00Z, as Neo4j 2026.11 makes it (the openCypher TCK's Temporal1), where each SQL store refused them as not
 * compiled. A float, a whole one too, or null as an argument, and nanoseconds outside 0 to 999999999, fail as the row reaches
 * them, as Neo4j fails them (42I51, 22N03); another kind the statement makes is refused as it compiles (refusals.yaml).
 * SQLite runs here; Postgres's and Oracle's SQL is checked for what it is made of.
 */
class FromEpochTest {

    private val case = CypherSpec.load("temporal.yaml").cases.single { it.name == "A moment of seconds or milliseconds since 1970" }

    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

    @Test
    fun `the spec's steps give Neo4j's rows on SQLite, or fail where they fail`() {
        val checked = SqliteStore().use { store ->
            case.steps.filter { it.runsOn("sqlite") }.onEach { step ->
                if (step.error != null) {
                    assertTrue(runCatching { store.rows(step.cypher, step.parameters) }.isFailure, step.cypher)
                } else {
                    val rows = store.rows(step.cypher, step.parameters)
                    if (step.rows != null) assertEquals(step.rows.map { ObjectMapper().writeValueAsString(it) }, rows, step.cypher)
                }
            }.size
        }
        assertEquals(26, checked)
    }

    @Test
    fun `each step compiles on Postgres and Oracle too, and none is refused`() {
        case.steps.filter { it.runsOn("postgres") }.forEach { step ->
            compilers.forEach { compiler -> compiler.compile(step.cypher, step.parameters) }
        }
    }

    @Test
    fun `a float, null or any value no whole number fails by name as the row reaches it, on SQLite`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {f: 1.0, k: 'x'})")
            mapOf(
                "RETURN datetime.fromepoch(1.5, 0)" to "datetime.fromepoch() of a float",
                "RETURN datetime.fromepoch(1, 1.0)" to "datetime.fromepoch() of a float",
                "RETURN datetime.fromepoch(null, 0)" to "datetime.fromepoch() of null",
                "RETURN datetime.fromepochmillis(null)" to "datetime.fromepochmillis() of null",
                "UNWIND [1, null] AS x RETURN datetime.fromepochmillis(x)" to "datetime.fromepochmillis() of null",
                "MATCH (n:T) RETURN datetime.fromepochmillis(n.f)" to "datetime.fromepochmillis() of a float",
                "MATCH (n:T) RETURN datetime.fromepochmillis(n.k)" to "datetime.fromepochmillis() of a text",
                "MATCH (n:T) RETURN datetime.fromepochmillis(n.none)" to "datetime.fromepochmillis() of null",
                // A CASE of integers with no ELSE, which the statement makes an integer, is null where no branch is taken.
                "UNWIND [1, 2] AS x RETURN datetime.fromepoch(CASE WHEN x = 1 THEN 1 END, 0)" to "datetime.fromepoch() of null",
            ).forEach { (cypher, named) ->
                val failure = runCatching { store.rows(cypher) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), "${FROM_EPOCH_KIND} $named", message = cypher)
            }
            listOf("RETURN datetime.fromepoch(0, 1500000000)" to "1500000000", "RETURN datetime.fromepoch(0, -1)" to "-1").forEach { (cypher, n) ->
                val failure = runCatching { store.rows(cypher) }.exceptionOrNull()
                assertContains(failure?.message.orEmpty(), "$FROM_EPOCH_NANOS $n", message = cypher)
            }
            // Past 9999, as any moment worked out past it.
            assertContains(runCatching { store.rows("RETURN datetime.fromepoch(253402300800, 0)") }.exceptionOrNull()?.message.orEmpty(), Temporals.LONG_YEAR.substringBefore(" ("))
        }
    }

    @Test
    fun `Postgres and Oracle test each argument as the row reaches it, unless the statement makes it an integer`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            val name = compiler::class.simpleName
            val read = compiler.compile("UNWIND [1, null] AS x RETURN datetime.fromepoch(x, x)", emptyMap()).sql
            assertContains(read, FROM_EPOCH_KIND, message = "$name:\n$read")
            assertContains(read, FROM_EPOCH_NANOS, message = "$name:\n$read")
            assertContains(read, "999999999", message = "$name:\n$read")
            // Integers written are read as they are: only the nanoseconds' range is tested.
            val written = compiler.compile("RETURN datetime.fromepoch(416779, 999999999)", emptyMap()).sql
            assertTrue(FROM_EPOCH_KIND !in written, "$name:\n$written")
            assertContains(written, FROM_EPOCH_NANOS, message = "$name:\n$written")
            // A float written fails as a row reaches it, not as the statement compiles, as Neo4j fails it.
            assertContains(compiler.compile("RETURN datetime.fromepochmillis(1.5)", emptyMap()).sql, FROM_EPOCH_KIND, message = name)
            assertContains(compiler.compile("RETURN datetime.fromepochmillis(\$m)", mapOf("m" to null)).sql, FROM_EPOCH_KIND, message = name)
        }
    }

    @Test
    fun `on Postgres the whole seconds and their fraction reach make_interval apart, so eleven digits of seconds keep the microsecond`() {
        // make_interval takes its seconds as a float8, whose 53 bits make 253402300799.999999 seconds 253402300800, a year past 9999.
        val sql = PostgresCypherCompiler("g").compile("RETURN toString(datetime.fromepoch(253402300799, 999999999))", emptyMap()).sql
        val seconds = Regex("""secs => CAST\((.*?) AS double precision\)\)""").findAll(sql).map { it.groupValues[1] }.toList()
        assertTrue(seconds.isNotEmpty(), sql)
        seconds.forEach { s -> assertTrue(s.toDoubleOrNull() != null || s.startsWith("trunc(") || Regex("""^(\S+) - trunc\(\1\)$""").matches(s), "$s\n$sql") }
    }

    @Test
    fun `the value is a moment the statement knows, so its fields and its order are read as a moment's`() {
        SqliteStore().use { store ->
            assertEquals(listOf("[1977,7,15,987,\"Z\"]"), store.rows("WITH datetime.fromepochmillis(237821673987) AS d RETURN [d.year, d.month, d.day, d.millisecond, d.offset]"))
            assertEquals(listOf("[\"1969-12-31T23:59:59.999Z\",\"1970-01-01T00:00:00.001Z\"]"),
                store.rows("UNWIND [1, -1] AS x WITH datetime.fromepochmillis(x) AS d ORDER BY d RETURN collect(toString(d))"))
        }
    }

    @Test
    fun `the value is a temporal value as the statement plans it, so a text key of it is refused, as of any moment`() {
        listOf("RETURN datetime.fromepochmillis(0)['year']", "WITH datetime.fromepoch(1, 0) AS d RETURN d['year']").forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = runCatching { compiler.compile(cypher, emptyMap()) }.exceptionOrNull()
                assertContains(refused?.message.orEmpty(), "A temporal value is not a map, a node or a relationship, and has no key", message = "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `a relationship is refused as it compiles, as a node is`() {
        compilers.forEach { compiler ->
            val refused = runCatching { compiler.compile("MATCH ()-[r]->() RETURN datetime.fromepochmillis(r)", emptyMap()) }.exceptionOrNull()
            assertEquals("datetime.fromepochmillis() takes numbers, not a relationship, as in Neo4j.", refused?.message, compiler::class.simpleName)
        }
    }

    @Test
    fun `a parameter given a date is refused as it compiles, over no rows too, as Neo4j refuses it when it plans the statement`() {
        // Measured on Neo4j 2026.11. A spec step can't give a date: refusals.yaml has the map's steps.
        val date = mapOf("d" to LocalDate.of(2024, 3, 15))
        listOf("RETURN datetime.fromepochmillis(\$d)", "UNWIND [] AS x RETURN datetime.fromepochmillis(\$d)", "RETURN datetime.fromepoch(0, \$d)").forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = runCatching { compiler.compile(cypher, date) }.exceptionOrNull()
                assertContains(refused?.message.orEmpty(), "takes numbers, not a temporal value, as in Neo4j.", message = "${compiler::class.simpleName}: $cypher")
            }
        }
    }

    @Test
    fun `toString() of a value is a text as it compiles, refused over no rows too, but not a value that may be a number`() {
        // Measured on Neo4j 2026.11: refused as it plans the statement (22NB1), and the CASE planned and run.
        listOf("RETURN datetime.fromepochmillis(toString(1))", "UNWIND [] AS x RETURN datetime.fromepochmillis(toString(x))", "RETURN datetime.fromepoch(0, toString(1))").forEach { cypher ->
            compilers.forEach { compiler ->
                val refused = runCatching { compiler.compile(cypher, emptyMap()) }.exceptionOrNull()
                assertContains(refused?.message.orEmpty(), "takes numbers, not a text, as in Neo4j.", message = "${compiler::class.simpleName}: $cypher")
            }
        }
        compilers.forEach { compiler -> compiler.compile("UNWIND [] AS x RETURN datetime.fromepochmillis(CASE WHEN x = 1 THEN 'a' ELSE 1 END) AS r", emptyMap()) }
    }

    @Test
    fun `Oracle adds the whole days of the seconds apart, as its interval of seconds fails past some ten digits`() {
        // ORA-01873 on NUMTODSINTERVAL(62167219201, 'SECOND'), measured on Oracle; the days and the seconds under a day are each held.
        // Since #779 the days are added to a moment moved into 2000 to 2399, and bound with the cycles they move it by.
        val seconds = Regex("""NUMTODSINTERVAL\((sh\d+\.v\d+) - 86400 \* FLOOR\(\1 / 86400\), 'SECOND'\)""")
        listOf("RETURN toString(datetime.fromepoch(\$s, 0)) AS r", "RETURN toString(datetime('1970-01-01T00:00Z') + duration({seconds: \$s})) AS r").forEach { cypher ->
            val sql = OracleCypherCompiler("g").compile(cypher, mapOf("s" to 62167219201L)).sql
            val s = seconds.find(sql)?.groupValues?.get(1)
            assertTrue(s != null && " + FLOOR($s / 86400) AS v1" in sql, "$cypher: $sql")
            assertFalse(Regex("""NUMTODSINTERVAL\(sh\d+\.v\d+, 'SECOND'\)""").containsMatchIn(sql), "$cypher: $sql")
        }
    }

    @Test
    fun `Oracle gives a number of seconds written under 10^9 as it is, and splits one past it inline`() {
        // Of the clock, which a number of days or seconds written that leaves it from 1600 on moves as it is (#779).
        val sql = OracleTemporalSql({ _, _ -> error("A number written is not shared.") }, { false })
        val t = OracleTemporalSql.CLOCK
        assertEquals("($t + (NUMTODSINTERVAL(1, 'DAY') + NUMTODSINTERVAL(-0.000001, 'SECOND')))", sql.addTime(t, "1", "-0.000001"))
        assertEquals(
            "($t + (NUMTODSINTERVAL(1 + FLOOR(62167219201 / 86400), 'DAY') + NUMTODSINTERVAL(62167219201 - 86400 * FLOOR(62167219201 / 86400), 'SECOND')))",
            sql.addTime(t, "1", "62167219201"),
        )
    }

    @Test
    fun `an item of an empty list is no text as it compiles, as Neo4j types it as any value`() {
        val cyphers = listOf(
            "UNWIND [] AS x RETURN datetime.fromepochmillis(x) AS r", "WITH [] AS l UNWIND l AS x RETURN datetime.fromepoch(x, x + 1) AS r",
        )
        cyphers.forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher, emptyMap()) } }
        SqliteStore().use { store -> cyphers.forEach { assertEquals(emptyList<String>(), store.rows(it), it) } }
    }

    @Test
    fun `the name is read whatever its case, as Cypher reads a function's`() {
        SqliteStore().use { store ->
            assertEquals(listOf("\"1970-01-01T00:00:01Z\""), store.rows("RETURN toString(DateTime.FromEpochMillis(1000))"))
        }
    }

    private companion object {
        const val FROM_EPOCH_KIND = "datetime.fromepoch() takes whole numbers of seconds and nanoseconds, and datetime.fromepochmillis() a whole number of milliseconds, as in Neo4j:"
        const val FROM_EPOCH_NANOS = "datetime.fromepoch() takes nanoseconds from 0 to 999999999, as in Neo4j, not"
    }
}
