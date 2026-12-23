package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#899: Neo4j 2026.11.0 gives a float, NaN or an infinity divided or taken % by an integer
 * zero worked out as the statement runs as by a float zero, an infinity or NaN, where 2026.10.1 failed it; an integer by an
 * integer zero fails still. What each store gives is the spec's (queries.yaml, "NaN worked out" and "A key worked out at run
 * time"): this runs SQLite's steps of both that read no stored graph, and the edges between an integer and a float.
 */
class SqliteByIntegerZeroTest {

    private val json = ObjectMapper()

    /** A value as SQLite's JSON gives it: NaN's tag as NaN, an infinity's `9e999` as one, an integer apart from a float. */
    private fun valueOf(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isObject && node.has("\$numberDouble") -> node["\$numberDouble"].asText().toDouble()
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isArray -> node.map(::valueOf)
        else -> json.treeToValue(node, Any::class.java)
    }

    /** A spec value with `{$float: …}` the double it names. */
    private fun expected(value: Any?): Any? = when (value) {
        is Map<*, *> -> if (value.keys == setOf("\$float")) (value["\$float"] as String).toDouble() else value.mapValues { (_, v) -> expected(v) }
        is List<*> -> value.map(::expected)
        is Int -> value.toLong()
        else -> value
    }

    private fun parameters(step: CypherSpec.Step) = step.parameters.mapValues { (_, v) -> expected(v) }

    @Test
    fun `the spec's steps of a number by an integer zero give Neo4j 2026_11's rows on SQLite`() {
        val queries = CypherSpec.load("queries.yaml").cases
        val byZero = Regex("""[/%] (0\b|${'$'}z|z\b|m\[k])""")
        val steps = queries.single { it.name == "NaN worked out" }.steps + queries.single { it.name == "A key worked out at run time" }.steps
        val checked = steps.filter { it.runsOn("sqlite") && "Person" !in it.cypher && byZero.containsMatchIn(it.cypher) }.onEach { step ->
            SqliteStore().use { store ->
                val result = runCatching { store.table(step.cypher, parameters(step)).map { row -> row.map { valueOf(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } } }
                if (step.error != null) assertTrue(result.isFailure, "${step.cypher}: expected a failure, was ${result.getOrNull()}")
                else {
                    fun ordered(rows: List<Any?>?) = if (step.unordered) rows?.sortedBy { it.toString() } else rows
                    assertEquals(ordered(step.rows?.map(::expected)), ordered(result.getOrThrow()), step.cypher)
                }
            }
        }
        assertTrue(checked.size >= 40, "${checked.size} steps checked")
    }

    @Test
    fun `an integer by an integer zero fails, and a float, NaN or an infinity by one is as by a float zero`() {
        SqliteStore().use { store ->
            fun value(cypher: String, parameters: Map<String, Any?>) = store.table(cypher, parameters).single().single().let { valueOf(json.readTree(it)) }
            val inf = Double.POSITIVE_INFINITY
            for ((x, quotient) in listOf(3.0 to inf, -3.0 to -inf, 0.0 to Double.NaN, Double.NaN to Double.NaN, inf to inf, -inf to -inf)) {
                assertEquals(quotient, value("RETURN \$x / \$z", mapOf("x" to x, "z" to 0L)), "$x / 0")
                assertEquals(Double.NaN, value("RETURN \$x % \$z", mapOf("x" to x, "z" to 0L)), "$x % 0")
                // By a float zero alike.
                assertEquals(quotient, value("RETURN \$x / \$z", mapOf("x" to x, "z" to 0.0)), "$x / 0.0")
            }
            // An integer, of a parameter, a row or the least long, by an integer zero fails; null by one is null.
            for (x in listOf(1L, 0L, Long.MIN_VALUE)) {
                assertTrue(store.run("RETURN \$x / \$z", mapOf("x" to x, "z" to 0L)).startsWith("fails: "), "$x / 0")
                assertTrue(store.run("RETURN \$x % \$z", mapOf("x" to x, "z" to 0L)).startsWith("fails: "), "$x % 0")
            }
            assertTrue(store.run("UNWIND [1, 2.0] AS x RETURN x / 0").startsWith("fails: "))
            assertEquals(listOf(null, null), listOf("/", "%").map { op -> value("RETURN \$n $op \$z", mapOf("n" to null, "z" to 0L)) })
            // An integer divided by a float zero is as before.
            assertEquals(inf, value("RETURN \$x / \$z", mapOf("x" to 1L, "z" to 0.0)))
        }
    }
}
