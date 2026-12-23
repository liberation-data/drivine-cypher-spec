package org.drivine.cypher

import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, an equality in a `MATCH`'s own `WHERE`, of a node's property with a value, is written with the labelled index of
 * the label its pattern names, as the node's pattern properties are, so Oracle reads that index and not every node of the
 * label (liberation-data/drivine-cypher-spec#917). Only an `=` the row must pass, of the `MATCH`'s own condition, and of the
 * labels that `MATCH` names: the index's test is null, not false, for a value it doesn't hold, and a nested condition's test
 * of the label isn't one every row passes (drivine-cypher-spec#373).
 */
class OracleWhereIndexTest {

    private val graph = GraphOptions("g", indexedProperties = setOf("Msg" to "id", "B" to "id"))

    private fun sql(cypher: String, parameters: Map<String, Any?> = mapOf("v" to "m1")): String =
        when (val compiled = CypherCompiler.compile(Store.ORACLE, graph, cypher, parameters)) {
            is Compiled -> compiled.sql
            else -> error("$cypher: $compiled")
        }

    /** Whether [sql] tests the labelled index of [label], whose columns test the node's label first: see `OracleSql.labelledIndex`. */
    private fun labelled(sql: String, label: String) = "== \"$label\")') THEN CASE" in sql

    @Test
    fun `a MATCH's own WHERE of a node's property equal to a value is read through the label's index`() {
        for (cypher in listOf(
            "MATCH (n:Msg) WHERE n.id = \$v RETURN n",
            "MATCH (n:Msg) WHERE n.id = \$v AND n.x = 1 RETURN n",
            "MATCH (m:Msg {id: 'm0'}) OPTIONAL MATCH (n:Msg) WHERE n.id = \$v RETURN n",
        )) assertTrue(labelled(sql(cypher), "Msg"), "$cypher:\n${sql(cypher)}")
        // Of the label whose index the graph has, of those its pattern names.
        assertTrue(labelled(sql("MATCH (n:A:B) WHERE n.id = \$v RETURN n"), "B"))
    }

    @Test
    fun `under NOT or OR, within a nested condition, or of a node the MATCH names no label of, no index's test is written`() {
        for (cypher in listOf(
            "MATCH (n:Msg) WHERE NOT (n.id = \$v) RETURN n",
            "MATCH (n:Msg) WHERE n.id = \$v OR n.x = 1 RETURN n",
            "MATCH (n:Msg) WHERE n.id = \$v XOR n.x = 1 RETURN n",
            "MATCH (n:Msg) WHERE CASE WHEN n.id = \$v THEN true ELSE false END RETURN n",
            "MATCH (m:Msg) WHERE EXISTS { MATCH (n:Msg) WHERE n.id = \$v } RETURN m",
            "MATCH (m:Msg) WHERE COUNT { MATCH (n:Msg) WHERE n.id = \$v } > 0 RETURN m",
            "MATCH (n:Msg) WITH n MATCH (n) WHERE n.id = \$v RETURN n",
            "MATCH (n:Msg) WITH n WHERE n.id = \$v RETURN n",
            "MATCH (n) WHERE n.id = \$v RETURN n",
        )) assertFalse(labelled(sql(cypher), "Msg"), "$cypher:\n${sql(cypher)}")
    }

    @Test
    fun `a value the index doesn't hold, a list or a text past 4000 bytes, is compared with no index's test`() {
        for (given in listOf(listOf(1, 2), "x".repeat(5000), "")) {
            assertFalse(labelled(sql("MATCH (n:Msg) WHERE n.id = \$v RETURN n", mapOf("v" to given)), "Msg"), "$given")
        }
    }
}
