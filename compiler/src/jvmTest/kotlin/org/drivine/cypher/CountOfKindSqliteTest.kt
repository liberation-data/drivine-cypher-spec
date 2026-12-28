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
 * liberation-data/drivine-cypher-spec#997: `left()`'s or `right()`'s length, or `substring()`'s start or length, that is no number
 * nor null as the row reads it, of a value Neo4j types as any value, fails there, as Neo4j 2026.11.0 fails it (22N01), where the SQL
 * stores gave null; so do `replace()`'s and `split()`'s texts, and `+` beside a temporal value or a truth value, that are a node or a
 * relationship as the row reads them. The forms Neo4j refuses when it plans the statement are refusals.yaml's, which
 * [CompilerRefusalTest] runs. What each gives is the spec's (writes.yaml): this runs SQLite's steps, the failures by name.
 */
class CountOfKindSqliteTest {

    private val writes = CypherSpec.load("writes.yaml")
    private val case = writes.cases.single { it.name == "A length or a start of a text function, or + beside a temporal value, of a value that may be of another kind" }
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

    /** A store with each library's own `drivine_split`, which the module doesn't implement, as Java gives it. */
    private fun store() = SqliteStore().also { store ->
        store.register(SqliteFunctions.SPLIT, object : org.sqlite.Function() {
            override fun xFunc() {
                val text = value_text(0) ?: return result()
                result(json.writeValueAsString(text.split(value_text(1) ?: return result())))
            }
        }, 2)
    }

    /**
     * How a failure of a step reads: named by the function or the operator, what it takes, and the kind the row read; or, in a
     * statement that writes, as its test of the kinds it reads fails it, before it writes anything.
     */
    private val named = Regex(
        """(\w+\(\) takes an integer for its (length|start), not a (node|relationship|text|truth value|list|map|temporal value)""" +
            """|\w+\(\) takes texts, not a (node|relationship)|\+ of a (node|relationship) takes a list, not a (temporal value|truth value)), as in Neo4j\.""" +
            """|A value is of a kind Neo4j fails the statement for""",
    )

    @Test
    fun `the spec's steps give Neo4j 2026_11's rows on SQLite, and fail by name where it fails`() {
        var failures = 0
        store().use { store ->
            val steps = case.steps.filter { it.runsOn("sqlite") }
            writes.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            store.run("MATCH (n) DETACH DELETE n")
            store.run(case.steps.first().cypher)
            steps.filter { it.error != null }.forEach { step ->
                val message = runCatching { store.table(step.cypher, step.parameters) }.exceptionOrNull()?.message.orEmpty()
                assertTrue(named.containsMatchIn(message), "${step.cypher}: $message")
                failures++
            }
        }
        assertEquals(26, failures)
    }

    @Test
    fun `a count that may be of another kind is tested on every store, and one the statement makes a number is not`() {
        val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
        val tested = mapOf(
            "MATCH (n:A) RETURN left('abc', [n, 1][0])" to "left() takes an integer for its length, not a",
            "MATCH (n:A) RETURN substring('abc', n.s)" to "substring() takes an integer for its start, not a",
            "MATCH (n:A) RETURN substring(n.name, 0, n.l)" to "substring() takes an integer for its length, not a",
            "MATCH (n:A) RETURN date() + [n, 'x'][0]" to "+ of a",
        )
        compilers.forEach { compiler ->
            tested.forEach { (cypher, message) ->
                val sql = compiler.compile(cypher).sql
                assertTrue(message in sql.replace("''", "'"), "${compiler::class.simpleName}: $cypher: $sql")
            }
            // None where the statement makes the count a number, nor where a parameter gives one, nor beside a temporal value no node can reach.
            listOf(
                "MATCH (n:A) RETURN left(n.name, 2)", "MATCH (n:A) RETURN left(n.name, size(n.name) - 1)", "MATCH (n:A) RETURN substring(n.name, 1, toInteger(n.l))",
                "MATCH (n:A) RETURN date() + duration('P1D')", "MATCH (n:A) RETURN n.d + duration('P1D')",
            ).forEach { cypher ->
                val sql = compiler.compile(cypher).sql
                // A text read from a property is tested for its kind (#1004), which is no count's test.
                assertTrue("takes an integer for its" !in sql && "+ of a" !in sql, "${compiler::class.simpleName}: $cypher: $sql")
            }
            val given = compiler.compile("MATCH (n:A) RETURN left(n.name, \$c)", mapOf("c" to 2L)).sql
            assertTrue("takes an integer for its length, not a" !in given.replace("''", "'"), "${compiler::class.simpleName}: $given")
        }
    }
}
