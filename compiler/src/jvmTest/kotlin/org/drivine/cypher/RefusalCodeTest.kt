package org.drivine.cypher

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.Failure
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.StoreValues
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    /** The code [cypher], given [parameters], is refused with on SQLite where the graph has the vector index `pv`, or null where it carries none. */
    private fun refusedCode(cypher: String, parameters: Map<String, Any?> = emptyMap()): String? {
        val compiler = SqliteCypherCompiler("g", null).also { it.vectorIndexes = listOf(VectorIndexSpec("Chunk", "embedding", 2, SimilarityFunction.COSINE, name = "pv")) }
        val refused = assertFailsWith<CompilerException>(cypher) { compiler.compile(cypher, parameters) }
        return refused.failure?.let { "${it.code.code};${it.neo4j}" }
    }

    @Test
    fun `a vector search refused as it compiles carries Neo4j's code for each value, and none for one Neo4j fails as it plans`() {
        // Neo4j 2026.11.0, measured for #1047.
        val search = "CALL db.index.vector.queryNodes('pv', \$k, \$q) YIELD node RETURN node.id"
        val q = listOf(1.0, 2.0)
        val argument = "Neo.ClientError.Statement.ArgumentError"
        val expected = listOf(
            mapOf("k" to null, "q" to q) to "52N37>22N06;$argument",
            mapOf("k" to 0L, "q" to q) to "52N37>22N38>22N03;$argument",
            mapOf("k" to 2147483648L, "q" to q) to "52N37>22N38>22N03;$argument",
            mapOf("k" to 1L, "q" to null) to "52N37>22N06;$argument",
            mapOf("k" to 1L, "q" to "a") to "52N37>22N38>22N01;Neo.ClientError.Statement.TypeError",
            mapOf("k" to 1L, "q" to listOf("a", "b")) to "52N37>22NBG;$argument",
            mapOf("k" to 1L, "q" to listOf(Double.NaN, 1.0)) to "52N37>22NBG;$argument",
            mapOf("k" to 1L, "q" to listOf(Double.POSITIVE_INFINITY, 1.0)) to "52N37>22NBG;$argument",
            mapOf("k" to 1L, "q" to listOf(1.0, 2.0, 3.0)) to "52N37>51N65;Neo.ClientError.Statement.TypeError",
            mapOf("k" to 1L, "q" to listOf(0.0, 0.0)) to "52N37>22NBG;$argument",
            // A text given as the number of neighbours Neo4j types as it plans (22G03>22N27): no code.
            mapOf("k" to "a", "q" to q) to null,
        )
        for ((parameters, code) in expected) assertEquals(code, refusedCode(search, parameters), "$parameters")
        assertEquals("52N37>22N38>22N03;$argument", refusedCode("CALL db.index.vector.queryNodes('pv', -1, [1.0, 2.0]) YIELD node RETURN node.id"))
        assertEquals("52N37>22N06;$argument", refusedCode("CALL db.index.vector.queryNodes('pv', null, [1.0, 2.0]) YIELD node RETURN node.id"))
    }

    @Test
    fun `a value refused that Neo4j fails as it plans carries no code`() {
        // LIMIT of a text or a truth value given, typed as Neo4j plans the statement (22G03>22N27).
        assertEquals(null, refusedCode("RETURN 1 AS x LIMIT \$p", mapOf("p" to "a")))
        assertEquals(null, refusedCode("RETURN 1 AS x LIMIT \$p", mapOf("p" to true)))
    }

    @Test
    fun `a property written as a map or a list of maps or lists carries Neo4j's code, in each write`() {
        val type = "22G03>22N01;Neo.ClientError.Statement.TypeError"
        val list = "22G03>22N39;Neo.ClientError.Statement.TypeError"
        for ((cypher, code) in listOf(
            "CREATE (n:Q) SET n.x = {a: 1}" to type, "CREATE (n:Q) SET n.x = [{a: 1}]" to type, "CREATE (n:Q) SET n.x = [[1]]" to list,
            "CREATE (n:Q {x: {a: 1}})" to type, "CREATE (n:Q {x: [[1, 2]]})" to list, "MATCH (n:Q) SET n += {x: [{a: 1}]}" to type,
            "WITH {a: 1} AS m CREATE (n:Q) SET n.x = [m]" to type, "WITH [1] AS l CREATE (n:Q {x: [l]})" to list,
        )) assertEquals(code, refusedCode(cypher), cypher)
    }

    @Test
    fun `a fragment refused carries its failure in the JSON answer, as a statement's refusal does`() {
        val answer = CypherJson.readTree(CompileJson.compile("""{"store": "sqlite", "graph": {"name": "g"}, "fragment": {"condition": "n.a = 9223372036854775807 + 1", "variables": {"n": {"node": "people_"}}}}"""))
        val failure = answer["failure"]!!.textValue()!!
        assertEquals(Carried(FailCode.ARITHMETIC_OVERFLOW, FailCode.ARITHMETIC_OVERFLOW.neo4j), FailCode.refused(failure))
        assertEquals(answer["refusal"]!!.textValue(), failure.substringAfter('|'))
    }

    @Test
    fun `a refusal raised inside a subquery, a CALL, a UNION, a write or a pattern comprehension keeps its code`() {
        val range = "22N38>22N03;Neo.ClientError.Statement.ArgumentError"
        for (cypher in listOf(
            "CALL { RETURN substring('a', -1) AS s } RETURN s",
            "UNWIND [1] AS x CALL (x) { RETURN substring('a', -1) AS s } RETURN s",
            "RETURN 1 AS s UNION RETURN substring('a', -1) AS s",
            "RETURN 1 AS s UNION ALL RETURN substring('a', -1) AS s",
            "MATCH (n) WHERE EXISTS { MATCH (n)-->(m) WHERE m.x = substring('a', -1) } RETURN n",
            "MATCH (n) RETURN COUNT { MATCH (n)-->(m) WHERE m.x = substring('a', -1) } AS c",
            "MATCH (n) RETURN [(n)-->(m) WHERE m.x = substring('a', -1) | m] AS l",
            "CREATE (n:Q {x: substring('a', -1)})",
            "MERGE (n:Q {k: 1}) ON CREATE SET n.x = substring('a', -1)",
            "MATCH (n:Q) FOREACH (i IN [1] | SET n.x = substring('a', -1))",
            "WITH 1 AS x WHERE x > 0 RETURN [y IN [1] | substring('a', -1)] AS l",
        )) assertEquals(range, refusedCode(cypher), cypher)
    }

    @Test
    fun `a store value the store can't hold carries DRIVINE_NOT_HELD`() {
        val refused = assertFailsWith<CompilerException> { StoreValues.text(Double.NaN, Store.SQLITE) }
        assertEquals(FailCode.DRIVINE_NOT_HELD(refused.message!!), refused.failure)
    }
}
