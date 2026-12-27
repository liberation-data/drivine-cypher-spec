package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#540: a compiler compiles each statement as a fresh one does, whatever it compiled before.
 * A statement that writes compiles to a procedure, and the one compiled after it, which only reads, was compiled as if in that
 * procedure: on Oracle a reduce() in it was refused, and its clock read as a block reads its own.
 */
class ReusedCompilerTest {

    private val write = "MATCH (n:K) SET n.seen = true"
    private val reads = listOf(
        "RETURN reduce(s = 0, x IN [1, 2] | s + x) AS total",
        "RETURN [[1] < [2], datetime().year > 0]",
        "MATCH (n:K) RETURN n.i ORDER BY n.l",
    )

    @Test
    fun onOracleAStatementThatReadsCompiledAfterOneThatWritesIsCompiledAsByAFreshCompiler() {
        for (read in reads) {
            val reused = OracleCypherCompiler("g")
            reused.compile(write)
            assertEquals(OracleCypherCompiler("g").compile(read).sql, reused.compile(read).sql, read)
        }
    }

    @Test
    fun onOracleAStatementCompiledAfterAnotherIsCompiledAsByAFreshCompiler() {
        // A read that declares a function, one hinted against the JSON table transformation, one that calls the store's
        // function of null-safe equality, and a write given a float, each then followed by one that does none of those.
        val pairs = listOf(
            ("MATCH (n:K) RETURN n.i ORDER BY n.l" to emptyMap<String, Any?>()) to ("MATCH (n:K) RETURN n.i" to emptyMap()),
            ("MATCH (n:K) WHERE n.i > 1 RETURN n.i" to emptyMap<String, Any?>()) to ("MATCH (n:K) RETURN n.i" to emptyMap()),
            ("MATCH (n:K) RETURN n.l = [1]" to emptyMap<String, Any?>()) to ("MATCH (n:K) RETURN n.i" to emptyMap()),
            ("CREATE (n:K {x: \$p})" to mapOf<String, Any?>("p" to 2.0)) to ("CREATE (n:K {x: \$p})" to mapOf("p" to mapOf("\$numberLong" to "5"))),
            // A truncation the first knew of a year from 1600 on, by the SQL of the names it bound: the second, a truncation of
            // another year bound to the same names, was read so too, and left out its test of a year Oracle holds none of.
            ("MATCH (n:CyTemporal) RETURN toString(date.truncate('month', n.d, {day: n.d30}))" to emptyMap<String, Any?>()) to
                ("MATCH (n:CyTemporal) RETURN toString(date.truncate('month', n.d, {year: 2023, day: n.d29}))" to emptyMap()),
        )
        for ((before, after) in pairs) {
            val reused = OracleCypherCompiler("g")
            reused.compile(before.first, before.second)
            val again = reused.compile(after.first, after.second).sql
            val fresh = OracleCypherCompiler("g")
            assertEquals(fresh.compile(after.first, after.second).sql, again, "${after.first} after ${before.first}")
            assertEquals(fresh.callsStoredNullsEqual, reused.callsStoredNullsEqual, "${after.first} after ${before.first}")
        }
    }

    @Test
    fun eachStoreCompilesAReadAfterAWriteAsAFreshCompilerDoes() {
        val stores = listOf<() -> SqlCypherCompiler>({ OracleCypherCompiler("g") }, { PostgresCypherCompiler("g") }, { SqliteCypherCompiler("g") })
        for (store in stores) {
            val reused = store()
            reused.compile(write)
            // No clock: SQLite writes the statement's time into its SQL, which two compiles give apart.
            val read = "MATCH (n:K) WHERE n.i > 1 RETURN n.i, [x IN n.l WHERE x > 0] ORDER BY n.i"
            assertEquals(store().compile(read).sql, reused.compile(read).sql, reused::class.simpleName)
        }
    }

    private val stores = listOf<() -> SqlCypherCompiler>({ OracleCypherCompiler("g") }, { PostgresCypherCompiler("g") }, { SqliteCypherCompiler("g") })

    @Test
    fun eachStoreNamesTheValuesAStatementBindsAsAFreshCompilerDoes() {
        // Each binds a value in a subquery, named sh1 by a fresh compiler, and was named on from the last statement's.
        val bound = listOf("UNWIND [[1, 2], [3]] AS xs RETURN min(xs), max(xs)", "WITH {x: 3.0} AS m, 'x' AS k RETURN m[k] / 0")
        for (store in stores) {
            val reused = store()
            val fresh = bound.map { store().compile(it).sql }
            assertTrue(fresh.any { "sh1." in it }, "${reused::class.simpleName} binds none: $fresh")
            bound.forEach { reused.compile(it) }
            assertEquals(fresh, bound.map { reused.compile(it).sql }, reused::class.simpleName)
        }
    }

    @Test
    fun eachStoreRefusesAParameterOfAnotherKindByTheValueGivenToEachCompileOfTheSameStatement() {
        // A text function's text, and a length, refused by the kind of the parameter's value (liberation-data/drivine-cypher-spec#997):
        // one compile's value decides that compile alone, so a statement compiled for a text and then given an integer is
        // refused, and compiled again for a text after the refusal as a fresh compiler compiles it.
        val cases = listOf(
            Triple("RETURN trim(\$p)", "a" as Any, 7L as Any) to "trim() takes a text, not a number, as in Neo4j.",
            Triple("RETURN left('abc', \$p)", 1L as Any, "x" as Any) to "left() takes an integer for its length, not a text, as in Neo4j.",
            Triple("RETURN substring('abc', 0, \$p)", 1.5 as Any, listOf(1L) as Any) to "substring() takes an integer for its length, not a list, as in Neo4j.",
        )
        for (store in stores) for ((statement, message) in cases) {
            val (cypher, taken, refused) = statement
            val fresh = store().compile(cypher, mapOf("p" to taken)).sql
            val reused = store()
            assertEquals(fresh, reused.compile(cypher, mapOf("p" to taken)).sql, "${reused::class.simpleName}: $cypher")
            assertEquals(message, assertFailsWith<CompilerException> { reused.compile(cypher, mapOf("p" to refused)) }.message, "${reused::class.simpleName}: $cypher")
            assertEquals(fresh, reused.compile(cypher, mapOf("p" to taken)).sql, "${reused::class.simpleName}: $cypher after its refusal")
        }
    }

    @Test
    fun eachStoreReportsOnlyTheWarningsOfTheStatementLastCompiledAsAFreshCompilerDoes() {
        // A RETURN of several items warns; a compiler reused after it carries that warning into no later statement, as a fresh
        // compiler, which warns only of what it is given, does not.
        val warns = "MATCH (n:K) RETURN n.a, n.b"
        val quiet = "MATCH (n:K) RETURN n.a"
        for (store in stores) {
            assertTrue(store().also { it.compile(warns) }.warnings.isNotEmpty(), "${store()::class.simpleName} does not warn")
            val reused = store()
            reused.compile(warns)
            reused.compile(quiet)
            assertEquals(emptyList<String>(), reused.warnings, "${reused::class.simpleName} carried a warning into a quiet statement")
            reused.compile(warns)
            assertEquals(store().also { it.compile(warns) }.warnings, reused.warnings, "${reused::class.simpleName} doubled a warning")
        }
    }

    @Test
    fun eachStoreChecksTheNamesToStringWritesAsAFreshCompilerDoesAfterAPatternIsMatched() {
        // toString() of a node checks each label's name by the store's match of a pattern: written as for the last `=~`'s
        // pattern, the one a statement before gave, or one before it in the same statement, rather than as for its own.
        val named = "MATCH (n:Person) RETURN toString(n)"
        for (store in stores) {
            val alone = store().compile(named).sql
            for (pattern in listOf("(?:a)b", "(?m)^a", "(a)\\\\1")) {
                val matched = "RETURN 'ab' =~ '$pattern'"
                val reused = store()
                reused.compile(matched)
                assertEquals(alone, reused.compile(named).sql, "${reused::class.simpleName}: $named after $matched")
                val both = store().compile("MATCH (n:Person) WHERE n.name =~ '$pattern' RETURN toString(n)").sql
                assertEquals(nameCheck(alone), nameCheck(both), "${reused::class.simpleName}: toString(n) beside =~ '$pattern'")
            }
        }
    }

    @Test
    fun eachStoreCompilesAFragmentAfterAWriteAndAWriteAfterAFragmentAsAFreshCompilerDoes() {
        val variables = mapOf("n" to FragmentVariable.Node("n_", listOf("K")))
        val parameters = mapOf<String, Any?>("p" to 1.5)
        val fragments = listOf<(SqlCypherCompiler) -> SqlFragment>(
            { it.condition("n.i > \$p AND n.l = [1]", variables, parameters) },
            { it.value("CASE WHEN any(x IN n.l WHERE x > \$p) THEN n.i + \$p END", variables, parameters) },
            { it.order("n.i", false, variables, parameters) },
        )
        val write = "MATCH (n:K) WHERE n.l = [1] SET n.x = \$p"
        for (store in stores) for (fragment in fragments) {
            val reused = store()
            reused.compile(write, parameters)
            assertEquals(fragment(store()), fragment(reused), reused::class.simpleName)
            assertEquals(store().compile(write, parameters).sql, reused.compile(write, parameters).sql, reused::class.simpleName)
        }
    }

    @Test
    fun eachStoreNamesTheValuesTwoFragmentsOfOneStatementBindWithinEachOwnSubquery() {
        // A library writes the fragments one compiler gives into one statement: each binds its values in subqueries named
        // from the start again, which is no clash as each name is read only within the subquery that names it.
        val variables = mapOf("n" to FragmentVariable.Node("n_", listOf("K")))
        for (store in stores) {
            val compiler = store()
            val condition = compiler.condition("toFloat(n.s) / 0 > 1", variables).terms
            val order = compiler.order("toFloat(n.t) / 0", false, variables).terms
            val (first, second) = listOf(condition, order).map { terms -> terms.flatMap { Regex("""\bsh\d+\b""").findAll(it).map { m -> m.value } }.toSet() }
            assertTrue(first.intersect(second).isNotEmpty(), "${compiler::class.simpleName} names apart: $first, $second")
            val terms = condition + order
            for (term in terms) {
                for (read in Regex("""\b(sh\d+)\.""").findAll(term)) {
                    assertTrue(subqueriesNaming(term, read.groupValues[1]).any { read.range.first in it }, "${compiler::class.simpleName}: ${read.value} outside its subquery in $term")
                }
            }
        }
    }

    /** How toString() checks a name in [sql], from its `':' || ` to the failure it gives, each row's name left out. */
    private fun nameCheck(sql: String): String {
        val at = sql.indexOf("'[A-Za-z_][A-Za-z0-9_]*'")
        return sql.substring(sql.lastIndexOf("':' || ", at), sql.indexOf(" ELSE ('' || ", at)).replace(Regex("""\b[a-z]+\d+\b"""), "#")
    }

    /** The spans of [sql]'s parenthesised subqueries that end by naming the rows [alias]: `(SELECT … FROM (…) alias)`. */
    private fun subqueriesNaming(sql: String, alias: String): List<IntRange> {
        val opened = ArrayDeque<Int>()
        val spans = mutableListOf<IntRange>()
        var quoted = false
        sql.forEachIndexed { i, c ->
            when {
                c == '\'' -> quoted = !quoted
                quoted -> {}
                c == '(' -> opened.addLast(i)
                c == ')' -> opened.removeLastOrNull()?.let { start -> if (sql.substring(start, i).endsWith(") $alias")) spans += start..i }
            }
        }
        return spans
    }
}
