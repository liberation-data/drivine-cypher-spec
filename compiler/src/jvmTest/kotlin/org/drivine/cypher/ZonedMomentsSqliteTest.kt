package org.drivine.cypher

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A moment in a time zone by name on SQLite keeps its zone through a conversion to its own kind and a truncation with fields
 * laid over, as Neo4j keeps it (liberation-data/drivine-cypher-spec#255): each gave the moment at its offset alone, its zone lost.
 * And a text of one is read as a literal's is, where one with no offset gave null.
 */
class ZonedMomentsSqliteTest {
    @Test
    fun `datetime() of a moment in a zone keeps the zone, stored, in a list or a text`() {
        SqliteStore().use { store ->
            store.run("CREATE (:Z {d: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), s: '2020-06-01T12:00+02:00[europe/stockholm]'})")
            assertEquals(
                "[[\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"]]",
                store.run("MATCH (n:Z) RETURN [toString(datetime(n.d)), toString(datetime(n.s))]"),
            )
            assertEquals(
                "[[\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-06-01T12:00:00Z\"]]",
                store.run("UNWIND [datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), datetime('2020-06-01T12:00Z'), 1] AS x WITH x WHERE x <> 1 RETURN collect(toString(datetime(x)))"),
            )
            // Of its own kind, a moment in a zone is equal to itself.
            assertEquals("[true]", store.run("MATCH (n:Z) RETURN datetime(n.d) = n.d"))
            // A text with no offset, its wall clock resolved in the zone, as a literal's is; and one with an offset the zone hasn't then fails, as Neo4j fails it.
            assertEquals(
                "[[\"2020-03-29T03:30:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00\",null]]",
                store.run("WITH ['2020-03-29T02:30[Europe/Stockholm]', '2020-06-01T12:00+02:00', 'hello'] AS l RETURN [x IN l | toString(datetime(x))]"),
            )
            assertEquals(true, store.run("WITH '2020-06-01T12:00+05:00[Europe/Stockholm]' AS s RETURN datetime(s)").startsWith("fails"))
        }
    }

    @Test
    fun `a text in a zone by name is read by datetime() alone, and only with a time of day, as Neo4j reads it`() {
        // Neo4j fails each with 22007, or 22003 for an offset Z the zone hasn't then; most gave a value, the zone's moment made of the kind.
        val invalid = listOf(
            "date('2020-06-01[Europe/Stockholm]')", "date('2020-06-01T12:00[Europe/Stockholm]')", "date('2020-06-01T12:00+02:00[Europe/Stockholm]')",
            "localdatetime('2020-06-01T12:00[Europe/Stockholm]')", "time('12:00[Europe/Stockholm]')", "time('2020-06-01T12:00[Europe/Stockholm]')",
            "time('12:00+01:00[Europe/Stockholm]')", "localtime('12:00[Europe/Stockholm]')", "localtime('2020-06-01T12:00[Europe/Stockholm]')",
            "datetime('12:00[Europe/Stockholm]')", "datetime('2020-06-01[Europe/Stockholm]')", "datetime('2020-06[Europe/Stockholm]')",
            "datetime('2020-06-01T12:00Z[Europe/Stockholm]')", "datetime('2020-06-01T12:00Z[Europe/London]')",
            "datetime('2020-06-01T12:00 [Europe/Stockholm]')", "datetime('2020-06-01T12:00[Europe/Stockholm] ')",
        )
        listOf(org.drivine.cypher.sql.SqliteCypherCompiler("g"), org.drivine.cypher.sql.PostgresCypherCompiler("g"), org.drivine.cypher.sql.OracleCypherCompiler("g")).forEach { compiler ->
            invalid.forEach { literal -> org.junit.jupiter.api.assertThrows<CompilerException>("${compiler::class.simpleName}: $literal") { compiler.compile("RETURN $literal") } }
        }
        SqliteStore().use { store ->
            // Neo4j's other forms, an hour alone, an offset without its colon and a zone in lower case, with the fraction kept.
            assertEquals(
                "[[\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"," +
                    "\"2020-06-01T12:00:00.500+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"]]",
                store.run(
                    "RETURN [toString(datetime('2020-06-01T12[Europe/Stockholm]')), toString(datetime('2020W23-1T12:00[Europe/Stockholm]')), " +
                        "toString(datetime('2020-153T12:00[Europe/Stockholm]')), toString(datetime('20200601T120000.5[Europe/Stockholm]')), " +
                        "toString(datetime('2020-06-01T12:00+0200[Europe/Stockholm]')), toString(datetime('2020-06-01T12:00[europe/stockholm]'))]",
                ),
            )
            // A text an expression gives that is none of a kind gives null, as any text that is no value of it does.
            val texts = listOf("2020-06-01T12:00[Europe/Stockholm]", "2020-06-01T12:00+02:00[Europe/Stockholm]", "12:00[Europe/Stockholm]", "2020-06-01[Europe/Stockholm]")
            fun of(x: String) = "[toString(date($x)), toString(localdatetime($x)), toString(time($x)), toString(localtime($x))]"
            val nulls = "[[null,null,null,null]]"
            texts.forEach { text -> assertEquals(nulls, store.run("RETURN ${of("\$s")}", mapOf("s" to text)), text) }
            store.run("CREATE (:Y {l: ${texts.joinToString(", ", "[", "]") { "'$it'" }}})")
            assertEquals("[[[null,null,null,null],[null,null,null,null],[null,null,null,null],[null,null,null,null]]]", store.run("MATCH (n:Y) RETURN [x IN n.l | ${of("x")}]"))
            assertEquals(
                "[[\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"]]",
                store.run("MATCH (n:Y) RETURN [x IN n.l[0..2] | toString(datetime(x))]"),
            )
            // datetime() of a text with a zone by name after no time of day fails, as Neo4j fails it (22007>22N36), where it was
            // null (liberation-data/drivine-cypher-spec#1050).
            for (i in 2..3) {
                val failed = store.run("MATCH (n:Y) RETURN toString(datetime(n.l[$i]))")
                assertEquals(org.drivine.cypher.sql.FailCode.TEMPORAL_PARSE, org.drivine.cypher.sql.FailCode.of(failed), failed)
            }
            // An offset Z before a zone that has another then fails, as Neo4j fails it.
            assertEquals(true, store.run("RETURN datetime(\$s)", mapOf("s" to "2020-06-01T12:00Z[Europe/London]")).startsWith("fails"))
            // A moment in a zone, not its text, is made a value of each kind, of a kind known or not.
            val moment = "datetime('2020-06-01T12:30[Europe/Stockholm]')"
            val made = "[[\"2020-06-01\",\"2020-06-01T12:30:00\",\"12:30:00+02:00\",\"12:30:00\"]]"
            assertEquals(made, store.run("RETURN ${of(moment)}"))
            assertEquals(made, store.run("UNWIND [$moment, 1] AS x WITH x WHERE x <> 1 RETURN ${of("x")}"))
            store.run("CREATE (:Z {d: $moment})")
            assertEquals(made, store.run("MATCH (n:Z) RETURN ${of("n.d")}"))
        }
    }

    @Test
    fun `a truncation with fields laid over keeps the moment's zone, the offset worked out again`() {
        SqliteStore().use { store ->
            assertEquals(
                "[[\"2020-03-29T05:00:00+02:00[Europe/Stockholm]\",\"2020-06-02T00:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T00:00:00.000000005+02:00[Europe/Stockholm]\",\"2020-01-15T00:00:00+01:00[Europe/Stockholm]\"]]",
                store.run(
                    "WITH datetime('2020-03-29T12:00[Europe/Stockholm]') AS spring, datetime('2020-06-03T12:00:00.123456789[Europe/Stockholm]') AS june " +
                        "RETURN [toString(datetime.truncate('day', spring, {hour: 5})), toString(datetime.truncate('week', june, {dayOfWeek: 2})), " +
                        "toString(datetime.truncate('month', june, {nanosecond: 5})), toString(datetime.truncate('year', june, {day: 15}))]",
                ),
            )
            // A moment at an offset alone is truncated as it always was.
            assertEquals("[\"2020-03-29T05:00:00Z\"]", store.run("RETURN toString(datetime.truncate('day', datetime('2020-03-29T12:00Z'), {hour: 5}))"))
        }
    }

    @Test
    fun `a moment's fraction of a second is read before its zone`() {
        SqliteStore().use { store ->
            store.run("CREATE (:Z {d: datetime('2020-06-01T12:30:15.5[Europe/Stockholm]')})")
            // Each gave the digits of the zone's offset after the fraction, or in place of none: 2 nanoseconds, 500.
            assertEquals(
                "[[0,0,0,500,500000,500000000]]",
                store.run("WITH datetime('2020-06-01T12:30[Europe/Stockholm]') AS d MATCH (n:Z) RETURN [d.millisecond, d.microsecond, d.nanosecond, n.d.millisecond, n.d.microsecond, n.d.nanosecond]"),
            )
        }
    }

    @Test
    fun `a time zone by name an expression gives fails naming it, not the value made of it`() {
        SqliteStore().use { store ->
            store.run("CREATE (:Z {z: 'Europe/Stockholm'}), (:Z {z: '+05:00'})")
            assertEquals(
                "[\"2020-01-01T00:00:00+05:00\"]",
                store.run("MATCH (n:Z) WHERE n.z STARTS WITH '+' RETURN toString(datetime({year: 2020, timezone: n.z}))"),
            )
            listOf("{year: 2020, timezone: n.z}", "{date: date('2020-01-01'), timezone: n.z}").forEach { map ->
                val failed = store.run("MATCH (n:Z) RETURN toString(datetime($map))")
                assertEquals(true, failed.startsWith("fails") && "not compiled to SQL yet: Europe/Stockholm" in failed, failed)
            }
        }
    }

    @Test
    fun `the duration between two moments of kinds the statement doesn't know is counted in the first's zone`() {
        SqliteStore().use { store ->
            val (from, to) = "datetime('2020-10-25T02:30+01:00[Europe/Stockholm]')" to "datetime('2020-06-02T03:00+02:00[Europe/Stockholm]')"
            fun of(a: String, b: String) = "[toString(duration.between($a, $b)), toString(duration.inDays($a, $b))]"
            // On the first's wall clock in its zone, the second moved into it, as of literals: not at the first's offset.
            assertEquals("[[\"P-4M-22DT-23H-30M\",\"P-144D\"]]", store.run("RETURN ${of(from, to)}"))
            store.run("CREATE (:Z {l: [$from, $to]})")
            // Each gave P-4M-23DT-30M and P-145D.
            assertEquals("[[\"P-4M-22DT-23H-30M\",\"P-144D\"]]", store.run("MATCH (n:Z) RETURN ${of("n.l[0]", "n.l[1]")}"))
        }
    }

    @Test
    fun `a local value of a kind the statement doesn't know, given a zone by name, is given it, not moved from UTC`() {
        SqliteStore().use { store ->
            // As of a kind known: its wall clock in the zone, the earlier of an hour repeated. Each gave the wall clock read at UTC
            // and moved, an hour later in June, the later 01:30 in October.
            assertEquals(
                "[\"2020-06-01T12:00:00+01:00[Europe/London]\", \"2020-06-01T13:00:00+01:00[Europe/London]\", \"2020-10-25T01:30:00+01:00[Europe/London]\"]",
                store.run("UNWIND [localdatetime('2020-06-01T12:00'), datetime('2020-06-01T12:00Z'), localdatetime('2020-10-25T01:30')] AS x RETURN toString(datetime({datetime: x, timezone: 'Europe/London'}))"),
            )
            assertEquals(
                "[\"2020-06-01T12:00:00+01:00[Europe/London]\", \"2020-06-01T13:00:00+01:00[Europe/London]\"]",
                store.run("UNWIND [localtime('12:00'), time('12:00Z')] AS t RETURN toString(datetime({date: date('2020-06-01'), time: t, timezone: 'Europe/London'}))"),
            )
        }
    }

    @Test
    fun `a repair of a row keeps a moment's zone by name`() {
        SqliteStore().use { store ->
            store.run("CREATE (:Z {d: datetime('2020-06-01T12:00[Europe/Stockholm]'), l: [datetime('2020-06-01T12:00[Europe/Berlin]')]})")
            // A key of one `$`, which layout 1 wrote, has the row written again: each moment of it gave its offset alone, its zone lost.
            val props = store.sql("SELECT json_set(props, '\$.\"\$x\"', 1) FROM g_node").single().single()!!
            val declarations = listOf(org.drivine.cypher.store.migrate.LayoutMigration.Declaration("Z", "d", org.drivine.cypher.store.migrate.LayoutMigration.Kind.of("datetime")!!))
            val repaired = org.drivine.cypher.store.migrate.LayoutRepair.repair(props, org.drivine.cypher.api.Store.SQLITE, listOf("Z"), declarations)
            assertEquals(true, repaired.changed)
            store.execute("UPDATE g_node SET props = '${repaired.props.replace("'", "''")}'")
            assertEquals(
                "[[\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\",\"2020-06-01T12:00:00+02:00[Europe/Berlin]\"]]",
                store.run("MATCH (n:Z) RETURN [toString(n.d), toString(n.l[0])]"),
            )
        }
    }

    @Test
    fun `a migration on SQLite keeps the zone by name of a moment layout 1 wrote, and refuses an offset the zone hasn't then`() {
        SqliteStore().use { store ->
            val declarations = listOf("c", "e", "x").map { org.drivine.cypher.store.migrate.LayoutMigration.Declaration("Z", it, org.drivine.cypher.store.migrate.LayoutMigration.Kind.of("datetime")!!) }
            // As java.time's ZonedDateTime wrote them: a zone by name, and a zone of a fixed offset, which no store holds, dropped as before.
            val rewrite = org.drivine.cypher.store.migrate.LayoutMigration.rewrite(
                "{\"c\":\"2020-06-01T12:00+02:00[Europe/Berlin]\",\"e\":\"2024-03-15T10:30+01:00[GMT+01:00]\",\"x\":\"2020-06-01T12:00+05:00[Europe/Berlin]\"}",
                org.drivine.cypher.api.Store.SQLITE, listOf("Z"), declarations,
            )
            assertEquals(listOf("x"), rewrite.invalid.map { it.property })
            store.execute("INSERT INTO g_node (labels, props) VALUES ('[\"Z\"]', '${rewrite.props.replace("'", "''")}')")
            // The zone was dropped: the moment at its offset alone, equal to no moment Neo4j holds of it.
            assertEquals(
                "[[\"2020-06-01T12:00:00+02:00[Europe/Berlin]\",\"2024-03-15T10:30:00+01:00\",true]]",
                store.run("MATCH (n:Z) RETURN [toString(n.c), toString(n.e), n.c = datetime('2020-06-01T12:00[Europe/Berlin]')]"),
            )
        }
    }

    @Test
    fun `a moment at its zone's local mean time is refused where the statement writes it, and fails by name where it is worked out`() {
        // An offset of seconds, Stockholm's before 1879, which no store's text holds yet (#968): the failure as the statement runs
        // was the refusal's fragment, no sentence.
        val message = "A moment in the time zone 'Europe/Stockholm' at an offset of seconds, its local mean time, is Cypher, and is not compiled to SQL yet."
        assertEquals(message, org.junit.jupiter.api.assertThrows<CompilerException> { org.drivine.cypher.sql.SqliteCypherCompiler("g").compile("RETURN datetime('1800-07-01T12:00[Europe/Stockholm]')") }.message)
        SqliteStore().use { store ->
            store.run("CREATE (:Z {d: datetime('1900-07-01T12:00[Europe/Stockholm]')})")
            listOf("n.d - duration('P100Y')", "datetime({datetime: localdatetime('1800-07-01T12:00'), timezone: 'Europe/Stockholm'})").forEach { moment ->
                val failed = store.run("MATCH (n:Z) RETURN toString($moment)")
                assertEquals(true, failed.startsWith("fails") && message in failed, failed)
            }
        }
    }

    @Test
    fun `a moment moved into a zone by name keeps its instant in an hour the zone repeats`() {
        SqliteStore().use { store ->
            // 01:30Z is the later 01:30 in London and the later 02:30 in Stockholm, where each gave the earlier, an hour before.
            assertEquals(
                "[[\"2020-10-25T01:30:00Z[Europe/London]\",\"2020-10-25T02:30:00+01:00[Europe/Stockholm]\",\"2020-10-25T01:30:00Z[Europe/London]\"]]",
                store.run(
                    "WITH datetime('2020-10-25T01:30Z') AS d RETURN [toString(datetime({datetime: d, timezone: 'Europe/London'})), " +
                        "toString(datetime({datetime: d, timezone: 'Europe/Stockholm'})), toString(datetime({datetime: datetime('2020-10-25T02:30+01:00[Europe/Stockholm]'), timezone: 'Europe/London'}))]",
                ),
            )
        }
    }
}
