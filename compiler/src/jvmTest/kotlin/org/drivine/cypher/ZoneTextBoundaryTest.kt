package org.drivine.cypher

import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.ZoneForm
import org.drivine.cypher.sql.ZoneFormTable
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * A time-zone text is read as Neo4j 2026.11.0 reads it, the same as the statement compiles and as it runs
 * (liberation-data/drivine-cypher-spec#1044): each of the 177 texts measured ([ZoneFormTable]), read as the statement runs,
 * written and given as a parameter. A text Neo4j fails fails with its 22000>22N11 (`SyntaxError`) as the statement runs and is
 * refused as no time zone as it compiles; one it reads is a value where the store makes one in it, and else refused as not
 * held, never as no zone.
 */
class ZoneTextBoundaryTest {

    private fun statement(zone: String) = "toString(datetime({year: 2020, month: 6, day: 1, hour: 12, timezone: $zone}))"

    private fun quoted(text: String) = "'" + text.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r")
        .replace("\t", "\\t").replace("\u0000", "\\u0000") + "'"

    /** Each form the zone is given in: read as the statement runs (a list a parameter gives), written, and a parameter. */
    private fun forms(zone: String) = listOf(
        "run" to ("UNWIND \$l AS tz RETURN ${statement("tz")}" to mapOf<String, Any?>("l" to listOf(zone))),
        "written" to ("RETURN ${statement(quoted(zone))}" to emptyMap()),
        "parameter" to ("RETURN ${statement("\$tz")}" to mapOf("tz" to zone)),
    )

    /** A zone Neo4j reads that the compiler makes a value in as it compiles, where a store's text holds it: `z`, an offset with no seconds written with them. */
    private fun compiled(zone: String) = zone == "z" || (zone.startsWith("+") || zone.startsWith("-")) && zone.endsWith(":00")

    private fun notCompiled(outcome: String, zone: String) =
        outcome == "fails: The time zone '$zone' is Cypher, and is not compiled to SQL yet." ||
            outcome == "fails: The offset with seconds '$zone' is Cypher, and is not compiled to SQL yet."

    @Test
    fun `each measured text gives Neo4j's answer on SQLite, read as the statement runs, written or given`() {
        val wrong = mutableListOf<String>()
        for (row in ZoneFormTable.rows) for ((form, statement) in forms(row.text)) SqliteStore().use { store ->
            val zone = row.text
            val outcome = store.run(statement.first, statement.second)
            val value = "[\"${row.neo4j}\"]"
            val right = when (row.form) {
                ZoneForm.NO_ZONE -> if (form == "run") FailCode.carried(outcome) == Carried(FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID)
                    else outcome == "fails: '$zone' is no time zone."
                ZoneForm.OFFSET -> outcome == value
                // SQLite makes a moment in a zone by name the statement writes or a parameter gives; one a row gives is not held yet.
                ZoneForm.REGION -> if (form == "run") FailCode.of(outcome) == FailCode.DRIVINE_NOT_HELD else outcome == value
                ZoneForm.HELD_NOT_YET -> when {
                    form == "run" -> FailCode.of(outcome) == FailCode.DRIVINE_NOT_HELD
                    compiled(zone) -> outcome == value
                    else -> notCompiled(outcome, zone)
                }
            }
            if (!right) wrong += "$form ${quoted(zone)} (${row.form}, Neo4j ${row.neo4j}): $outcome"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} wrong:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun `each measured text written or given is read alike on Postgres and Oracle, a zone by name not held`() {
        val wrong = mutableListOf<String>()
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) for (row in ZoneFormTable.rows) {
            val zone = row.text
            for ((form, statement) in forms(zone).drop(1)) {
                val refusal = runCatching { compiler.compile(statement.first, statement.second) }.exceptionOrNull()
                val right = when (row.form) {
                    ZoneForm.NO_ZONE -> refusal is CompilerException && refusal.message == "'$zone' is no time zone."
                    ZoneForm.OFFSET -> refusal == null
                    ZoneForm.REGION -> refusal is CompilerException && notCompiled("fails: ${refusal.message}", zone)
                    ZoneForm.HELD_NOT_YET -> if (compiled(zone)) refusal == null else refusal is CompilerException && notCompiled("fails: ${refusal.message}", zone)
                }
                if (!right) wrong += "${compiler::class.simpleName} $form ${quoted(zone)} (${row.form}): $refusal"
            }
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} wrong:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun `the run-time test on each store tells a zone Neo4j reads from a text that is none`() {
        val held = "^(z|[+-]((0[0-9]|1[0-7]):[0-5][0-9]:[0-5][0-9]|18:00:00)|([Uu][Tt][Cc]|[Gg][Mm][Tt]|[Uu][Tt])"
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g"))) {
            val name = compiler::class.simpleName
            for (sql in listOf(
                compiler.compile("UNWIND ['a'] AS tz RETURN ${statement("tz")}").sql,
                compiler.compile("UNWIND ['a'] AS tz RETURN toString(datetime({datetime: datetime('2020-01-01T00:00Z'), timezone: tz}))").sql,
            )) {
                assertTrue(held in sql, "$name: $sql")
                // A zone by name: SQLite asks its zone function for the id; Postgres and Oracle, which hold no zone's name yet,
                // test its shape alone.
                if (compiler is SqliteCypherCompiler) assertTrue("drivine_zone('id', " in sql, "$name: $sql")
                else {
                    assertTrue("'^[A-Za-z][A-Za-z0-9_+-]+(/[A-Za-z][A-Za-z0-9_+-]*)*" in sql, "$name: $sql")
                    // UTC, GMT or UT and a sign, which starts no zone's name, is no zone where ZONE_HELD_NOT_YET doesn't take it.
                    assertTrue("'^([Uu][Tt][Cc]?|[Gg][Mm][Tt])[+-]'" in sql, "$name: $sql")
                }
                assertTrue("22000>22N11;Neo.ClientError.Statement.SyntaxError|A time zone is Z" in sql, "$name: $sql")
            }
        }
    }
}
