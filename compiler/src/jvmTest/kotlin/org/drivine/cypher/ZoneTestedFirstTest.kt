package org.drivine.cypher

import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * A time zone read as the statement runs is tested before a value is made of it (liberation-data/drivine-cypher-spec#1048,
 * #1050). On Postgres and Oracle the value was made of the zone's text first, and the test came after: the store's timestamp
 * cast, Postgres's `<graph>_held` and Oracle's `<graph>_era` failed first, quoting the text, so a zone holding `25N13|y` was read
 * as that code; a zone by name made an invalid date, whose error was mapped to Neo4j's 22000 where Neo4j answers. And a moment's
 * text with a zone in brackets, read as the statement runs, was null on Postgres and Oracle, and on SQLite where the zone was
 * an offset. Neo4j 2026.11.0's answers.
 */
class ZoneTestedFirstTest {

    private val bracketed = "MATCH (p:Z) RETURN toString(datetime('2020-01-01T00:00[' + p.tz + ']'))"

    private val bracketedWrite = "MATCH (p:Z) SET p.d = datetime('2020-01-01T00:00[' + p.tz + ']') RETURN toString(p.d)"

    /** What a statement on SQLite gives of the zone [zone] held by a node: its rows, or the failure's code and Neo4j's error code. */
    private fun outcome(statement: String, zone: String): Any = SqliteStore().use { store ->
        store.run("CREATE (:Z {tz: \$tz})", mapOf("tz" to zone))
        val given = store.run(statement)
        if (given.startsWith("fails: ")) FailCode.carried(given) ?: FAILS else given
    }

    @Test
    fun `a moment's text read as the statement runs with a zone in brackets is the moment in it, or fails as Neo4j fails it, on SQLite`() {
        val wrong = mutableListOf<String>()
        for ((zone, wanted) in bracketedOnSqlite) for (statement in listOf(bracketed, bracketedWrite)) {
            val given = outcome(statement, zone)
            if (given != wanted) wrong += "'$zone' in $statement: $wanted wanted, $given given"
        }
        // A date with a zone in brackets is no moment: Neo4j fails it, 22007>22N36, whatever the zone.
        for (zone in listOf("Europe/Paris", "bogus", "+02:00")) {
            val given = outcome("MATCH (p:Z) RETURN toString(datetime('2020-01-01[' + p.tz + ']'))", zone)
            if (given != parse) wrong += "'$zone' after a date: $parse wanted, $given given"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `a zone read as the statement runs beside a moment is tested before the date is made, on SQLite`() {
        // Neo4j answers a zone by name; SQLite, which holds one, refuses one read as the statement runs as not held (zoneText,
        // #255), before the date is made; a signed text that is no offset fails as Neo4j fails it, and any other as not held.
        val wrong = mutableListOf<String>()
        val statements = listOf(
            "MATCH (p:Z) RETURN toString(datetime({datetime: datetime('2020-01-01T00:00Z'), timezone: p.tz}))",
            "MATCH (p:Z) RETURN toString(time({time: time('12:00Z'), timezone: p.tz}))",
        )
        for (statement in statements) for ((zone, wanted) in listOf("Europe/Paris" to notHeld, "+02" to invalid, "1 25N13|y" to notHeld)) {
            val given = outcome(statement, zone)
            if (given != wanted) wrong += "'$zone' in $statement: $wanted wanted, $given given"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `on Postgres and Oracle a zone read as the statement runs is tested before the value is made of it`() {
        // The zone's text, as the row gives it, is never joined into the text the store's timestamp cast, `<graph>_held` or
        // `<graph>_era` reads, only after a failure's message, which Oracle joins so: what is joined is the text the zone's test
        // passed, so the zone's failures are written twice, where the value is made and after it, as on SQLite.
        val raw = mapOf(
            "PostgresCypherCompiler" to Regex("""(?<!: ' )\|\| CASE WHEN jsonb_typeof\(\(n[0-9]+\.props -> 'tz'\)\) = 'string' THEN \(n[0-9]+\.props -> 'tz'\) #>> '\{\}' END"""),
            "OracleCypherCompiler" to Regex("""(?<!: ' )\|\| CASE WHEN JSON_VALUE\(n[0-9]+\.props, '\$\.tz\.type\(\)'\) = 'string' THEN JSON_VALUE\(n[0-9]+\.props, '\$\.tz'\) END"""),
        )
        val wrong = mutableListOf<String>()
        for (compiler in compilers) for (statement in zoned) {
            val name = compiler::class.simpleName!!
            val sql = compiler.compile(statement).sql
            raw[name]?.find(sql)?.let { wrong += "$name, $statement: the zone's text is joined as the row gives it: ${it.value}" }
            val tests = Regex.escape("DRIVINE_NOT_HELD|A time zone that is not Z").toRegex().findAll(sql).count()
            if (tests < 2) wrong += "$name, $statement: the zone is tested $tests time(s), not where the value is made"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `on Postgres and Oracle a moment's text with a zone in brackets fails by name as not held, else as Neo4j fails it`() {
        val wrong = mutableListOf<String>()
        for (compiler in compilers.take(2)) for (statement in listOf(bracketed, bracketedWrite)) {
            val name = compiler::class.simpleName!!
            val sql = compiler.compile(statement).sql
            if ("DRIVINE_NOT_HELD|A moment''s text with a time zone by name" !in sql) wrong += "$name, $statement: no zone by name refused in $sql"
            if ("22007>22N36|" !in sql) wrong += "$name, $statement: no text Neo4j can't parse failed in $sql"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    companion object {
        private val compilers: List<SqlCypherCompiler> = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))

        /** Statements that make a value in a time zone read as they run. */
        private val zoned = listOf(
            "MATCH (p:Z) RETURN datetime({year: 2020, month: 1, day: 1, timezone: p.tz})",
            "MATCH (p:Z) RETURN time({hour: 1, timezone: p.tz})",
            "MATCH (p:Z) RETURN datetime({date: date('2020-01-01'), timezone: p.tz})",
            "MATCH (p:Z) RETURN datetime({datetime: datetime('2020-01-01T00:00Z'), timezone: p.tz})",
            "MATCH (p:Z) SET p.d = datetime({year: 2020, timezone: p.tz}) RETURN p.d",
        )

        private val notHeld = Carried(FailCode.DRIVINE_NOT_HELD, null)

        /** Neo4j's 22000>22N11 and `SyntaxError`: a time zone by no name a zone has. */
        private val invalid = Carried(FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)

        /** Neo4j's 22007>22N36 and `SyntaxError`: a text that is no moment. */
        private val parse = Carried(FailCode.TEMPORAL_PARSE, FailCode.TEMPORAL_PARSE.neo4j)

        /**
         * A failure with no code: the host's of a time zone by no name the zone database has, which Neo4j fails with 22000>22N11,
         * and which names the zone, of a zone's characters alone, never a bar, so no code.
         */
        private const val FAILS = "fails, with no code"

        /**
         * A zone in brackets after a moment's time of day, and what Neo4j 2026.11.0 gives of `datetime('2020-01-01T00:00[' + p.tz + ']')`:
         * the moment where the zone is one by name, 22000>22N11 where the brackets hold a name no zone has, which SQLite's host fails
         * with no code, and 22007>22N36 where they hold a character no zone's name has, a colon, a bar, a bracket, or nothing.
         * `[Z]`, which Neo4j reads as UTC, SQLite's host fails as no zone it holds.
         */
        val bracketedOnSqlite = listOf(
            "Europe/Paris" to "[\"2020-01-01T00:00:00+01:00[Europe/Paris]\"]",
            "europe/paris" to "[\"2020-01-01T00:00:00+01:00[Europe/Paris]\"]",
            "UTC" to "[\"2020-01-01T00:00:00Z[UTC]\"]",
            "Etc/GMT+1" to "[\"2020-01-01T00:00:00-01:00[Etc/GMT+1]\"]",
            "Mars/Olympus" to FAILS, "bogus" to FAILS, "+02" to FAILS, "+0200" to FAILS, "EST" to FAILS,
            "Europe Paris" to FAILS, "a.b" to FAILS, "~x" to FAILS,
            "+02:00" to parse, "+02:00:00" to parse, "UTC+01:00" to parse, "x:y" to parse, "" to parse, "1 25N13|y" to parse,
            "Europe/25N13|y" to parse, "(25N13|y" to parse, "Europe/Paris]" to parse, "[Europe/Paris" to parse,
        )
    }
}
