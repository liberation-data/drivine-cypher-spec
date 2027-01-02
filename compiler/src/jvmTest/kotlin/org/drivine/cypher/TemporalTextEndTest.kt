package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.sql.Temporal
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * A temporal text read as the statement runs is tested against its kind's pattern to the text's end, on each store
 * (liberation-data/drivine-cypher-spec#1051). Oracle's `$` matches before a line break that ends the text too, so on Oracle
 * `'2020-01-01\n'`, read from a row, a parameter or the store, passed as a date and gave one, as each other kind did, where
 * Neo4j 2026.11.0 fails it (22007>22N36) and Postgres and SQLite give null, as for any text of no kind's pattern. Oracle's
 * test of a text's kind, and of its year from 1600 on (its `adPattern`), ends at `\z`, as SQLite's does; Postgres's `$` is the text's end alone.
 * The patterns that read part of a text already tested, its offset or a duration's time, are as they were.
 */
class TemporalTextEndTest {

    private val functions = listOf("date", "localtime", "time", "localdatetime", "datetime", "duration")

    /** Each form a text is read in as the statement runs: an item of a list, a parameter, the store's, and one a write reads. */
    private fun forms(function: String) = listOf(
        "UNWIND ['x'] AS s RETURN toString($function(s))",
        "RETURN toString($function(\$s))",
        "MATCH (p:Z) RETURN toString($function(p.s))",
        "MATCH (p:Z) SET p.d = $function(p.s) RETURN toString(p.d)",
    )

    /**
     * A date's base of no kind the statement knows, of a function with a date: tested first as of a year from 1000 on, read as
     * it is, and then as of its kind (`Temporals.ofKinds`).
     */
    private fun based(function: String) = "MATCH (p:Z) RETURN toString($function({date: p.s, day: 5}))".takeIf { function in setOf("date", "localdatetime", "datetime") }

    /** The texts of [sql] that a pattern ends with `$` in: each SQL text but the JSON path `'$'`. */
    private fun endingWithDollar(sql: String) =
        Regex("'([^']*+(?:''[^']*+)*+)'").findAll(sql).map { it.groupValues[1] }.filter { it.endsWith("$") && it != "$" }.toSet()

    /** Whether [pattern] tests the whole of a text as of a kind: a kind's own pattern, or its test of a year from 1000 (Oracle's 1600) on. */
    private fun ofKind(pattern: String) = listOf("^-?[0-9]{4}", "^[1-9][0-9]{3}", "^(1[6-9]|[2-9][0-9])[0-9]{2}", "^[0-9]{2}:", "^(-?)P").any(pattern::startsWith)

    @Test
    fun `each of Oracle's tests of a text's kind ends at the text's end`() {
        val oracles = listOf(OracleCypherCompiler("g"), OracleCypherCompiler("g", true, true, emptySet(), null, true, true, true))
        val wrong = mutableListOf<String>()
        for (compiler in oracles) for (function in functions) for (cypher in forms(function)) {
            val sql = compiler.compile(cypher, mapOf("s" to "x")).sql
            endingWithDollar(sql).filter(::ofKind).takeIf { it.isNotEmpty() }?.let { wrong += "$cypher: $it" }
            // The kind's own test, where the text is read as one.
            val kind = Temporal.entries.first { it.function == function }
            if ("'${kind.pattern.removeSuffix("$")}\\z'" !in sql) wrong += "$cypher: no ${kind.pattern} ending at \\z"
        }
        // The test of a base's year from 1600 on, where Oracle's calendar is Gregorian, ends at the text's end too.
        for (compiler in oracles) for (cypher in functions.mapNotNull(::based)) {
            val sql = compiler.compile(cypher, emptyMap()).sql
            endingWithDollar(sql).filter(::ofKind).takeIf { it.isNotEmpty() }?.let { wrong += "$cypher: $it" }
            if ("'^(1[6-9]|[2-9][0-9])[0-9]{2}-[0-9]{2}-[0-9]{2}\\z'" !in sql) wrong += "$cypher: no year from 1600 on ending at \\z"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `Postgres's patterns end with its dollar and SQLite's at the text's end, as before`() {
        // Postgres's `$` is the text's end alone; SQLite's regex() wrote `\z` already.
        val stores = listOf<Pair<SqlCypherCompiler, String>>(PostgresCypherCompiler("g") to "$", SqliteCypherCompiler("g") to "\\z")
        val wrong = mutableListOf<String>()
        for ((compiler, end) in stores) for (function in functions) for (cypher in forms(function)) {
            val sql = compiler.compile(cypher, mapOf("s" to "x")).sql
            val kind = Temporal.entries.first { it.function == function }
            val pattern = if (compiler is SqliteCypherCompiler && kind == Temporal.DATE_TIME) Temporal.ZONED_DATE_TIME else kind.pattern
            // SQLite's write is SQL the host is given as a text, each quote in it doubled.
            val tested = compiler !is SqliteCypherCompiler || " SET " !in cypher
            if (tested && "'${pattern.removeSuffix("$")}$end'" !in sql) wrong += "${compiler::class.simpleName} $cypher: no $pattern ending at $end"
            if (end != "$" && endingWithDollar(sql).isNotEmpty()) wrong += "${compiler::class.simpleName} $cypher: ${endingWithDollar(sql)}"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }
}
