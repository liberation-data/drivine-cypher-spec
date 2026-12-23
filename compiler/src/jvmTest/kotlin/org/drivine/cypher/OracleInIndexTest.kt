package org.drivine.cypher

import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a `MATCH`'s own `WHERE` of a node's property `IN` a list given is read through the labelled index of the label
 * its pattern names, as an equality is, where the index holds a key of every item: the items are all texts, all numbers or
 * all truth values, none of them the empty text, a text past 4,000 bytes, Long max or the float 2^63, which the index keeps
 * no key of, or apart from its equal (liberation-data/drivine-cypher-spec#917).
 */
class OracleInIndexTest {

    private val graph = GraphOptions("g", indexedProperties = setOf("Msg" to "id"))

    private fun sql(cypher: String, list: List<Any?>): String =
        when (val compiled = CypherCompiler.compile(Store.ORACLE, graph, cypher, mapOf("l" to list))) {
            is Compiled -> compiled.sql
            else -> error("$cypher: $compiled")
        }

    /** Whether [sql] reads the labelled index of `Msg` for an `IN`: the label's test, then the key among the items'. */
    private fun indexedIn(sql: String) = "== \"Msg\")') THEN CASE" in sql && "IN (SELECT" in sql && "JSON_TABLE(" in sql

    @Test
    fun `a property IN a list of one kind the index holds is read through the label's index`() {
        for (list in listOf(listOf("m1", "m2"), listOf("m1", null), listOf(1, 2.5, 3L), listOf(true))) {
            assertTrue(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", list)), "$list")
        }
    }

    @Test
    fun `a list of two kinds, of an item the index holds no key of, under NOT, or of a node the MATCH names no label of, has no index test`() {
        for (list in listOf(listOf("m1", 2), listOf("m1", ""), listOf("m1", "x".repeat(5000)), listOf(9223372036854775807L), listOf(9.223372036854775807E18), listOf(listOf(1)), listOf(null))) {
            assertFalse(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", list)), "$list")
        }
        assertFalse(indexedIn(sql("MATCH (n:Msg) WHERE NOT n.id IN \$l RETURN n", listOf("m1"))))
        assertFalse(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$l OR n.x = 1 RETURN n", listOf("m1"))))
        assertFalse(indexedIn(sql("MATCH (n) WHERE n.id IN \$l RETURN n", listOf("m1"))))
    }
}
