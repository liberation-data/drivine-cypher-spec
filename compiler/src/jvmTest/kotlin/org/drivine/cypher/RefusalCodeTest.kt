package org.drivine.cypher

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.Store
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.Failure
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A value the compiler fails as it compiles, where Neo4j fails it as the statement runs, carries the fail channel's code
 * (liberation-data/drivine-cypher-spec#1047): each spec step with a `code` that a SQL store's compiler refuses carries it, its
 * message the refusal's, and the JSON answer gives it beside `refusal` as `failure`, where a refusal of no code is as before.
 * The steps of the cases of #1047 that compile, read as the statement runs, fail so on SQLite.
 */
class RefusalCodeTest {

    private val files = listOf("refusals.yaml", "queries.yaml", "writes.yaml", "temporal.yaml")

    /** The cases of #1047, each step of which runs without the spec's graph. */
    private val read = setOf("A value Neo4j fails carries Neo4j's code, written, given or read", "A temporal value Neo4j fails carries Neo4j's code, written, given or read")

    private fun expected(code: String): Carried {
        val failCode = FailCode.entries.single { it.code == code.substringBefore(';') }
        return Carried(failCode, if (';' in code) code.substringAfter(';') else failCode.neo4j)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> expanded(value: T): T = when (value) {
        is Map<*, *> -> (if (value.keys == setOf("\$float")) (value["\$float"] as String).toDouble() else value.mapValues { (_, v) -> expanded(v) }) as T
        is List<*> -> value.map { expanded(it) } as T
        else -> value
    }

    @Test
    fun `each spec step with a code that a SQL store refuses carries it, and each read as it runs fails so on SQLite`() {
        val wrong = mutableListOf<String>()
        var refused = 0
        var ran = 0
        for (file in files) for (case in CypherSpec.load(file).cases) for (step in case.steps) {
            val code = step.code ?: continue
            val wanted = expected(code)
            for (store in Store.entries.filter { step.runsOn(it.id) }) {
                val where = "$file, ${case.name}, on ${store.id}: ${step.cypher}"
                when (val result = CypherCompiler.compile(store, GraphOptions("g"), step.cypher, expanded(step.parameters))) {
                    is Refusal -> {
                        refused++
                        val failure = result.failure
                        if (failure == null) wrong += "$where: refused with no code: ${result.message}"
                        else if (Carried(failure.code, failure.neo4j) != wanted || failure.message != result.message) wrong += "$where: ${failure.payload()}"
                    }
                    else -> if (store == Store.SQLITE && case.name in read) SqliteStore().use { sqlite ->
                        ran++
                        val outcome = sqlite.run(step.cypher, expanded(step.parameters))
                        val carried = if (outcome.startsWith("fails: ")) FailCode.carried(outcome) else null
                        if (carried != wanted) wrong += "$where: $outcome"
                    }
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        assertTrue(refused >= 500, "$refused refusals checked")
        assertTrue(ran >= 4, "$ran read as they run")
    }

    @Test
    fun `the JSON answer gives a refusal's failure beside it, and a refusal of no code as before`() {
        fun answer(cypher: String) = CompileJson.compile("""{"store": "sqlite", "graph": {"name": "g"}, "cypher": "$cypher"}""")
        val message = "substring() takes a start from 0 to 2147483647, as in Neo4j."
        assertEquals("""{"refusal":"$message","failure":"22N38>22N03|$message"}""", answer("RETURN substring('a', -1)"))
        val text = "'2015-366' is no date: Invalid date 'DayOfYear 366' as '2015' is not a leap year"
        assertEquals("""{"refusal":"$text","failure":"22000>22N11;Neo.ClientError.Statement.SyntaxError|$text"}""", answer("RETURN date('2015-366')"))
        assertEquals("""{"refusal":"A truncation to a unit an expression gives is Cypher, and is not compiled to SQL yet."}""", answer("WITH 'day' AS u RETURN date.truncate(u, date())"))
        // Read back by the structured read a host makes of it, never by the pattern.
        assertEquals(Carried(FailCode.INVALID_VALUE, FailCode.TEMPORAL_TEXT_INVALID), FailCode.refused(FailCode.INVALID_VALUE(text, FailCode.TEMPORAL_TEXT_INVALID).payload()))
    }

    @Test
    fun `a refusal's failure is its message, byte for byte`() {
        val refusal = kotlin.runCatching { Failure(FailCode.ARGUMENT_VALUE, "a") }.getOrThrow()
        assertTrue(kotlin.runCatching { CompilerException("b", failure = refusal) }.isFailure, "a failure of another message")
        assertEquals(refusal, CompilerException("a", failure = refusal).failure)
    }
}
