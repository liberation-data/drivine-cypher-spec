package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#931 and #947: a node's or a relationship's identity through tail(), reverse(), slices, `+`,
 * collect(), an index, a comprehension, an UNWIND and a UNION, against Neo4j 2026.11's answers (`identity/neo4j-931-probe.txt`, one
 * statement a line after its seed, each with what Neo4j gives, what each SQL store gave at v0.69.0, and what it must give). Each
 * line runs on SQLite after the seed: one that must answer gives Neo4j's answer; any other gives it or is refused by name, as a
 * [CompilerException], and never another answer, which would be a silent wrong one. On Postgres and Oracle each compiles, but where
 * it may stay refused by name.
 */
class IdentityGateSqliteTest {

    private class Line(val id: String, val cypher: String, val neo4j: String, val was: Map<String, String>, val must: String) {
        /** Whether [store] must give Neo4j's answer: where the line says so, or says so where v0.69.0 gave it there. */
        fun answers(store: String) = must == "ANSWER" || must.startsWith("ANSWER (") && was.getValue(store) == neo4j
    }

    private val lines = requireNotNull(javaClass.getResource("/identity/neo4j-931-probe.txt")).readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            // A statement may hold " | " (a comprehension's), so the columns are read from both ends.
            val columns = line.split(" | ")
            val tail = columns.takeLast(5)
            val was = tail.subList(1, 4).associate { column -> column.substringBefore(": ") to column.substringAfter(": ").substringBefore(" / ") }
            Line(columns.first(), columns.subList(1, columns.size - 5).joinToString(" | "), tail[0], was, tail[4])
        }

    private val json = ObjectMapper()

    /** A value as the probe writes one: an integer `I:1`, a float `D:1.0`, a list in brackets, anything else as its text. */
    private fun show(node: JsonNode): String = when {
        node.isNull -> "null"
        node.isIntegralNumber -> "I:${node.longValue()}"
        node.isNumber -> "D:${node.doubleValue()}"
        node.isTextual -> node.asText()
        node.isArray -> node.joinToString(",", "[", "]") { show(it) }
        else -> node.toString()
    }

    private fun shown(table: List<List<String>>) =
        table.joinToString(",", "[", "]") { row -> if (row.size == 1) show(json.readTree(row[0])) else row.joinToString(",", "[", "]") { show(json.readTree(it)) } }

    @Test
    fun `each line gives Neo4j's answer on SQLite or, where it may, is refused by name, and compiles on Postgres and Oracle`() {
        assertTrue(lines.size == 106 && lines.first().id == "seed", "${lines.size}")
        val wrong = mutableListOf<String>()
        SqliteStore().use { store ->
            store.register("drivine_reverse", object : org.sqlite.Function() {
                override fun xFunc() = result(value_text(0)?.reversed())
            }, 1)
            lines.forEach { line ->
                val got = runCatching { shown(store.table(line.cypher)) }
                val refused = got.exceptionOrNull() is CompilerException
                when {
                    got.getOrNull() == line.neo4j -> Unit
                    refused && !line.answers("sqlite") -> Unit
                    else -> wrong += "sqlite ${line.id}: ${got.getOrNull() ?: got.exceptionOrNull()} where Neo4j gives ${line.neo4j} (${line.must})"
                }
                listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g")).forEach { (store, compiler) ->
                    val failure = runCatching { compiler.compile(line.cypher) }.exceptionOrNull()
                    if (failure != null && (failure !is CompilerException || line.answers(store))) wrong += "$store ${line.id}: $failure"
                }
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }
}
