package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqlCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.SqliteFunctions
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#1007: `split()` by a list of separators cuts at each of them, as Neo4j 2026.11.0 does,
 * where the SQL stores gave null: written in the statement, read from the row, or a separator only the row tells is a text or
 * a list. The spec's case runs here on SQLite in memory; Postgres and Oracle run it in the libraries' store tests.
 */
class SplitByListTest {

    private val json = ObjectMapper()

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    /** `drivine_split`, which each library registers itself, as drivine4j's `SqliteSplitFunction` gives it, for a text separator. */
    private class Split : org.sqlite.Function() {
        override fun xFunc() {
            val text = value_text(0)
            val separator = value_text(1)
            if (text == null || separator == null) return result()
            val parts = when {
                text.isEmpty() -> listOf(text)
                separator.isEmpty() -> text.codePoints().toArray().map { String(Character.toChars(it)) }
                else -> text.split(separator)
            }
            result(ObjectMapper().writeValueAsString(parts))
        }
    }

    @Test
    fun `the spec's case gives Neo4j 2026_11's rows on SQLite`() {
        val name = "split() by a list of separators"
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name == name }) }
        assertEquals(listOf(name), spec.cases.map { it.name })
        var steps = 0
        SqliteStore().use { store ->
            store.register(SqliteFunctions.SPLIT, Split(), 2)
            spec.tests("sqlite", before = {}) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
        }
        assertEquals(21, steps)
    }

    @Test
    fun `a separator the statement knows is a text or a list is split as that alone, and one the row tells as either`() {
        // What each store's SQL writes for a text separator and for a list.
        val byText = mapOf(SqliteCypherCompiler::class to "drivine_split(", PostgresCypherCompiler::class to "NULLIF(", OracleCypherCompiler::class to "REPLACE(JSON_SERIALIZE(")
        val byList = mapOf(SqliteCypherCompiler::class to "drivine_split_list(", PostgresCypherCompiler::class to "regexp_split_to_array(", OracleCypherCompiler::class to "LISTAGG(")
        listOf<SqlCypherCompiler>(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            fun sql(cypher: String, parameters: Map<String, Any?> = emptyMap()) = compiler.compile(cypher, parameters).sql
            val (text, list) = byText.getValue(compiler::class) to byList.getValue(compiler::class)
            listOf(sql("MATCH (n:P) RETURN split(n.s, ',')"), sql("MATCH (n:P) RETURN split(n.s, \$p)", mapOf("p" to ",")), sql("MATCH (n:P) WITH n, 'x' AS t RETURN split(n.s, t)")).forEach {
                assertTrue(text in it, it)
                assertFalse(list in it, it)
            }
            listOf(sql("MATCH (n:P) RETURN split(n.s, [',', ';'])"), sql("MATCH (n:P) RETURN split(n.s, \$p)", mapOf("p" to listOf(",")))).forEach {
                assertTrue(list in it, it)
                assertFalse(text in it, it)
            }
            sql("MATCH (n:P) RETURN split(n.s, n.ls)").let {
                assertTrue(list in it && text in it, it)
            }
        }
    }

    @Test
    fun `Oracle takes the items out one after another where one is empty, and fails a text too long for that by name`() {
        val sql = OracleCypherCompiler("g").compile("MATCH (n:P) RETURN split(n.s, n.ls)").sql
        // Each item taken out of what the one before left, in a MODEL, as Neo4j takes them out (#1007).
        assertTrue("MODEL DIMENSION BY (" in sql, sql)
        assertTrue("split() by a list of the empty text and two or more other texts takes a text of at most 1333 bytes as JSON writes it in ASCII on Oracle, not " in sql, sql)
    }

    @Test
    fun `a list that holds a value of another kind than text gives null, in a read and in a write`() {
        SqliteStore().use { store ->
            store.register(SqliteFunctions.SPLIT, Split(), 2)
            assertEquals("[]", store.run("CREATE (:P {s: 'a,b'})"))
            // Neo4j stores no list of two kinds, so the row tells it as the statement runs.
            assertEquals("[null]", store.run("MATCH (n:P) RETURN split(n.s, [n, [',', 1]][1])"))
            assertEquals("[null]", store.run("MATCH (n:P) RETURN split(n.s, [',', 1])"))
            // A null before it is null, and after it, the value of another kind decides: null too, for now (#1004).
            assertEquals("[null]", store.run("MATCH (n:P) RETURN split(n.s, [n, [null, 1]][1])"))
            assertEquals("[null]", store.run("MATCH (n:P) RETURN split(n.s, [n, [1, null]][1])"))
            // A condition over it is false for the row, and fails nothing (#453).
            assertEquals("[]", store.run("MATCH (n:P) WHERE split(n.s, [n, [',', 1]][1]) = ['a', 'b'] RETURN n.s"))
            assertEquals("[\"a,b\"]", store.run("MATCH (n:P) WHERE split(n.s, [n, [',', 1]][1]) IS NULL RETURN n.s"))
            // A write writes null, so removes the property, as split() by a separator of another kind does.
            assertEquals("[]", store.run("MATCH (n:P) SET n.r = split(n.s, [n, [',', 1]][1]), n.k = split(n.s, [n, 1][1])"))
            assertEquals("[null]", store.run("MATCH (n:P) RETURN n.r"))
            assertEquals("[null]", store.run("MATCH (n:P) RETURN n.k"))
        }
    }
}
