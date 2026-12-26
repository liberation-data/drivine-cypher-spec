package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#931: a node's or a relationship's identity through tail(), reverse(), slices, `+`, collect(), an
 * index, a comprehension, an UNWIND, a UNION and an order, beside values of other kinds, against Neo4j 2026.11's answers
 * (`identity/neo4j-931-probe.txt`: one statement a line after its seed, with what Neo4j gives, what each SQL store gave at v0.69.0, and
 * what it must give). Each line runs on SQLite after the seed: an `ANSWER` line gives Neo4j's answer; an `ANSWER-OR-NAMED` line gives
 * it or is refused by name, as a [CompilerException], never another answer, which would be a silent wrong one. On Postgres and Oracle
 * each line compiles, or an `ANSWER-OR-NAMED` one is refused by name.
 */
class IdentityProbeSqliteTest {

    private class Line(val id: String, val cypher: String, val neo4j: String, val must: String)

    private val lines = requireNotNull(javaClass.getResource("/identity/neo4j-931-probe.txt")).readText().lines()
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            // A statement may hold " | " (a comprehension's), so the columns are read from both ends.
            val columns = line.split(" | ")
            val tail = columns.takeLast(5)
            Line(columns.first(), columns.subList(1, columns.size - 5).joinToString(" | "), tail[0], tail[4])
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
    fun `the probe's lines are as many of each kind as it was written with`() {
        // The seed and 113 forms: 56 that must answer, 57 that may be refused by name.
        assertEquals(114, lines.size)
        assertEquals("seed", lines.first().id)
        assertEquals(57, lines.count { it.must == "ANSWER" })
        assertEquals(57, lines.count { it.must == "ANSWER-OR-NAMED" })
    }

    @Test
    fun `each line gives Neo4j's answer on SQLite or, where it may, is refused by name, and compiles on Postgres and Oracle`() {
        val wrong = mutableListOf<String>()
        val report = StringBuilder()
        SqliteStore().use { store ->
            // reverse() of a text, as each library registers it: the statements here reverse lists, which the SQL does itself.
            store.register("drivine_reverse", object : org.sqlite.Function() {
                override fun xFunc() = result(value_text(0)?.reversed())
            }, 1)
            lines.forEach { line ->
                val got = runCatching { shown(store.table(line.cypher)) }
                val refused = got.exceptionOrNull() is CompilerException
                val outcome = when {
                    got.getOrNull() == line.neo4j -> "answer"
                    refused && line.must == "ANSWER-OR-NAMED" -> "named"
                    else -> {
                        wrong += "sqlite ${line.id}: ${got.getOrNull() ?: got.exceptionOrNull()} where Neo4j gives ${line.neo4j} (${line.must})"
                        "WRONG"
                    }
                }
                report.append("${line.id}\t${line.must}\t$outcome\t${got.getOrNull() ?: got.exceptionOrNull()?.message?.lineSequence()?.first()}\n")
                listOf("postgres" to PostgresCypherCompiler("g"), "oracle" to OracleCypherCompiler("g")).forEach { (store, compiler) ->
                    val failure = runCatching { compiler.compile(line.cypher) }.exceptionOrNull()
                    if (failure != null && (failure !is CompilerException || line.must == "ANSWER")) wrong += "$store ${line.id}: $failure"
                }
            }
        }
        println(report)
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }
}
