package org.drivine.cypher

import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A time-zone offset is read as Neo4j 2026.11.0 reads one: `Z`, or `±HH:MM` with two-digit hours and the colon, minutes 00-59,
 * at most 18:00 (liberation-data/drivine-cypher-spec#1045). Neo4j fails every other text that starts with a sign with 22000>22N11
 * (`SyntaxError`), whether it is written, given as a parameter or read as the statement runs; the compiler took `'+0100'`,
 * `'+01'` and the like as an offset, and the run-time test `'+18:01'`, `'+24:00'` and `'+01:60'` too, and gave a value.
 */
class ZoneOffsetGrammarTest {

    private fun statement(zone: String) = "toString(datetime({year: 2020, month: 6, day: 1, hour: 12, timezone: $zone}))"

    private fun quoted(text: String) = "'" + text.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r") + "'"

    /** Each form the zone is given in: read as the statement runs, written, and a parameter. */
    private fun forms(zone: String) = listOf(
        "run" to ("UNWIND [${quoted(zone)}] AS tz RETURN ${statement("tz")}" to emptyMap<String, Any?>()),
        "written" to ("RETURN ${statement(quoted(zone))}" to emptyMap()),
        "parameter" to ("RETURN ${statement("\$tz")}" to mapOf("tz" to zone)),
    )

    @Test
    fun `an offset Neo4j refuses fails in each form, as Neo4j fails it`() {
        val wrong = mutableListOf<String>()
        for (zone in refused) for ((form, statement) in forms(zone)) SqliteStore().use { store ->
            val outcome = store.run(statement.first, statement.second)
            val expected = if (form == "run") {
                // Neo4j's 22000>22N11 and SyntaxError, as drivine_temporal carries them for a temporal text it can't read.
                FailCode.carried(outcome) == Carried(FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID) && zone in outcome
            } else outcome == "fails: '$zone' is no time zone."
            if (!outcome.startsWith("fails: ") || !expected) wrong += "$form '$zone': $outcome"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `an offset Neo4j reads gives Neo4j's value in each form`() {
        val wrong = mutableListOf<String>()
        for ((zone, value) in accepted) for ((form, statement) in forms(zone)) SqliteStore().use { store ->
            val outcome = store.run(statement.first, statement.second)
            if (outcome != "[\"$value\"]") wrong += "$form '$zone': $value wanted, $outcome given"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `an offset with seconds Neo4j reads is its offset where its seconds are none, written or given, and else not held`() {
        val wrong = mutableListOf<String>()
        for (zone in listOf("+01:00:00", "+01:30:45", "+18:00:00", "-00:00:00", "+17:59:59")) for ((form, statement) in forms(zone)) SqliteStore().use { store ->
            val outcome = store.run(statement.first, statement.second)
            val expected = when {
                form == "run" -> FailCode.of(outcome) == FailCode.DRIVINE_NOT_HELD
                zone.endsWith(":00") -> outcome == "[\"2020-06-01T12:00:00${if (zone.startsWith("-00")) "Z" else zone.dropLast(3)}\"]"
                else -> outcome == "fails: The offset with seconds '$zone' is Cypher, and is not compiled to SQL yet."
            }
            if (!expected) wrong += "$form '$zone': $outcome"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `the run-time test on each store takes only Neo4j's offset, and fails a signed text that is none with Neo4j's code`() {
        val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))
        for (compiler in compilers) {
            val sql = compiler.compile("UNWIND ['+01:00'] AS tz RETURN ${statement("tz")}").sql
            val name = compiler::class.simpleName
            assertTrue("^(Z|[+-]((0[0-9]|1[0-7]):[0-5][0-9]|18:00))" in sql, "$name: $sql")
            assertFalse("'^(Z|[+-][0-9]{2}:?[0-9]{2})" in sql, "$name: $sql")
            assertTrue("22000>22N11;Neo.ClientError.Statement.SyntaxError|" in sql, "$name: $sql")
            assertTrue("DRIVINE_NOT_HELD|" in sql, "$name: $sql")
        }
    }

    @Test
    fun `the run-time test ends at the text's end, not before a line break that ends it`() {
        // Oracle's `$` matches before a line break that ends the text too: `'+01:00\n'` and `'Z\n'` read as rows gave a value
        // there, `12:00:00+01:00`, where Neo4j fails them (22000>22N11). Postgres's `$` is the text's end alone, and SQLite's
        // is written `\z`. Each of Oracle's requests, its rows as text, its values encoded again and its reads as text, too.
        val offset = "[+-]((0[0-9]|1[0-7]):[0-5][0-9]|18:00)"
        val seconds = "[+-]((0[0-9]|1[0-7]):[0-5][0-9]:[0-5][0-9]|18:00:00)"
        val ends = listOf(
            PostgresCypherCompiler("g") to "$",
            OracleCypherCompiler("g") to "\\z",
            OracleCypherCompiler("g", true, true, emptySet(), null, true, true, true) to "\\z",
            SqliteCypherCompiler("g") to "\\z",
        )
        for ((compiler, end) in ends) {
            val sql = compiler.compile("UNWIND ['+01:00'] AS tz RETURN ${statement("tz")}").sql
            val name = compiler::class.simpleName
            assertTrue("'^(Z|$offset)$end'" in sql, "$name: $sql")
            assertTrue("'^$seconds$end'" in sql, "$name: $sql")
        }
    }

    @Test
    fun `a written or given offset Neo4j refuses is refused on each store`() {
        val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))
        val wrong = mutableListOf<String>()
        for (compiler in compilers) for (zone in refused) {
            for ((form, statement) in forms(zone).drop(1)) {
                val refusal = runCatching { compiler.compile(statement.first, statement.second) }.exceptionOrNull()
                if (refusal !is CompilerException || refusal.message != "'$zone' is no time zone.") wrong += "${compiler::class.simpleName} $form '$zone': $refusal"
            }
        }
        for (compiler in compilers) for ((zone, value) in accepted) {
            val sql = compiler.compile("RETURN ${statement(quoted(zone))}").sql
            if ("'${value.removePrefix("2020-06-01T12:00:00")}'" !in sql) wrong += "${compiler::class.simpleName} '$zone': no constant ${value.removePrefix("2020-06-01T12:00:00")}"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    companion object {
        /**
         * The texts #1045 names, offsets with seconds past their range, and an offset with a line break, a space or fullwidth
         * digits: each of them Neo4j 2026.11.0 fails with 22000>22N11 (SyntaxError) in every form.
         */
        val refused = listOf(
            "+0100", "+0130", "+18:01", "+24:00", "+01:60", "+01", "+1", "+010000", "+00", "+18", "-0", "+19", "+1:00", "+01:0",
            "+18:00:01", "-18:00:01", "+01:00:60", "+01:00\n", "+01:00\r\n", "+01:00 ", "+０１:００",
        )

        /** Offsets Neo4j 2026.11.0 reads, and the value it gives of each. */
        val accepted = listOf(
            "Z" to "2020-06-01T12:00:00Z", "+01:00" to "2020-06-01T12:00:00+01:00", "+01:30" to "2020-06-01T12:00:00+01:30",
            "+14:00" to "2020-06-01T12:00:00+14:00", "+18:00" to "2020-06-01T12:00:00+18:00", "-18:00" to "2020-06-01T12:00:00-18:00",
            "+00:00" to "2020-06-01T12:00:00Z", "-00:00" to "2020-06-01T12:00:00Z",
        )
    }
}
