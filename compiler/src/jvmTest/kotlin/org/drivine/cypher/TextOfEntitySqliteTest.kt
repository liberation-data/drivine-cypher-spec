package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteFunctions
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#932: a function of texts, `+` beside a value that is no list, and `=~`'s pattern, of a value
 * Neo4j types as any value that is a node or a relationship as the row reads it, fail there, as Neo4j 2026.11.0 fails them (22N01),
 * where the SQL stores gave null; the forms Neo4j refuses when it plans the statement are refusals.yaml's, which
 * [CompilerRefusalTest] runs. What each gives is the spec's (writes.yaml): this runs SQLite's steps, the failures by name.
 */
class TextOfEntitySqliteTest {

    private val writes = CypherSpec.load("writes.yaml")
    private val case = writes.cases.single { it.name == "A function of texts, + or =~ of a value that may be a node or a relationship" }
    private val json = ObjectMapper()

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isBoolean -> node.booleanValue()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    /** A store with each library's own `drivine_split` and `drivine_reverse`, which the module doesn't implement, as Java gives them. */
    private fun store() = SqliteStore().also { store ->
        store.register(SqliteFunctions.SPLIT, object : org.sqlite.Function() {
            override fun xFunc() {
                val text = value_text(0) ?: return result()
                result(json.writeValueAsString(text.split(value_text(1) ?: return result())))
            }
        }, 2)
        store.register(SqliteFunctions.REVERSE, object : org.sqlite.Function() {
            override fun xFunc() = value_text(0)?.let { result(StringBuilder(it).reverse().toString()) } ?: result()
        }, 1)
    }

    /** How a failure of [cypher], a step's, reads: named by the function or the operator, and the node or the relationship. */
    private val named = Regex("""(\w+\(\)|\+ of a (node|relationship)|=~) takes (a text|texts|a text or a list|a list), not a (node|relationship|text|number), as in Neo4j\.""")

    @Test
    fun `the spec's steps give Neo4j 2026_11's rows on SQLite, and fail by name where it fails`() {
        var failures = 0
        store().use { store ->
            val steps = case.steps.filter { it.runsOn("sqlite") }
            writes.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            // Each failure names what it takes, and the node or the relationship the row read.
            store.run("MATCH (n) DETACH DELETE n")
            store.run(case.steps.first().cypher)
            steps.filter { it.error != null }.forEach { step ->
                val message = runCatching { store.table(step.cypher, step.parameters) }.exceptionOrNull()?.message.orEmpty()
                assertTrue(named.containsMatchIn(message), "${step.cypher}: $message")
                failures++
            }
        }
        assertEquals(65, failures)
    }

    @Test
    fun `a node or a relationship a value may be is tested for on every store, and a text where one might be is not`() {
        val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
        val tested = mapOf(
            "MATCH (n:A) RETURN trim([n, 'x'][0])" to "trim() takes a text, not a",
            "MATCH (n:A) RETURN replace('a', 'b', [n, 'x'][0])" to "replace() takes texts, not a",
            "MATCH (n:A) RETURN reverse(n)" to "reverse() takes a text or a list, not a",
            "MATCH (n:A) RETURN [n, 'x'][0] + 'x'" to "+ of a",
            "MATCH (n:A) RETURN 'a' =~ [n, 'x'][0]" to "=~ takes a text, not a",
        )
        compilers.forEach { compiler ->
            tested.forEach { (cypher, message) ->
                val sql = compiler.compile(cypher).sql
                assertTrue(message in sql.replace("''", "'"), "${compiler::class.simpleName}: $cypher: $sql")
            }
            // None where no node can reach the value, nor in a STARTS WITH, nor where a node is the text matched, as Neo4j gives null.
            // A text read from a property is tested for its kind (#1004), which names no node.
            listOf(
                "MATCH (n:A) RETURN trim(n.name)", "MATCH (n:A) RETURN trim(['x', 'y'][0])", "MATCH (n:A) RETURN n.name + 'x'",
                "MATCH (n:A) RETURN [n, 'x'][0] STARTS WITH 'a'", "MATCH (n:A) RETURN [n, 'x'][0] =~ 'a'", "MATCH (n:A) RETURN n + [1]",
            ).forEach { cypher ->
                val sql = compiler.compile(cypher).sql.replace("''", "'")
                assertTrue("node, as in Neo4j." !in sql && " takes a list, not a " !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
        }
    }
}
