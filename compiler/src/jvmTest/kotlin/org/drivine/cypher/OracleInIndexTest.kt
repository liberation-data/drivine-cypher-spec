package org.drivine.cypher

import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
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

    private fun sql(cypher: String, list: List<Any?>): String = sql(cypher, mapOf("l" to list))

    private fun sql(cypher: String, parameters: Map<String, Any?>): String =
        when (val compiled = CypherCompiler.compile(Store.ORACLE, graph, cypher, parameters)) {
            is Compiled -> compiled.sql
            else -> error("$cypher: $compiled")
        }

    /** Whether [sql] reads the labelled index of `Msg` for an `IN`: the label's test, then the key among the items'. */
    private fun indexedIn(sql: String) = "== \"Msg\")') THEN CASE" in sql && "IN (SELECT" in sql && "JSON_TABLE(" in sql

    @Test
    fun `a property IN a list of one kind the index holds is read through the label's index`() {
        for (list in listOf(listOf("m1", "m2"), listOf("m1", null), listOf(1, 2.5, 3L), listOf(true), listOf(7.0), listOf(1e300, -0.0), listOf(9007199254740993L))) {
            assertTrue(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", list)), "$list")
        }
        // A list in a map given, as a list given.
        assertTrue(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$p.ids RETURN n", mapOf("p" to mapOf("ids" to listOf("m1", "m2"))))))
    }

    /**
     * Each subquery of the keys is hinted against coalescing, as each a condition reads on Oracle is (drivine-cypher-spec#252):
     * where the graph doesn't say which index the label has, the range index's and the uniqueness constraint's are each
     * compared with the items' keys, each in a subquery of its own.
     */
    @Test
    fun `the items' keys are read in a subquery hinted against coalescing`() {
        val sql = sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", listOf("m1", "m2"))
        assertEquals(2, Regex("IN \\(SELECT /\\*\\+ NO_COALESCE_SQ \\*/ CASE JSON_VALUE\\(j\\.item").findAll(sql).count(), sql)
        assertEquals(emptyList(), PredicateSubqueries.unhinted(sql), sql)
    }

    @Test
    fun `a list of two kinds, of an item the index holds no key of, under NOT, or of a node the MATCH names no label of, has no index test`() {
        for (list in listOf(listOf("m1", 2), listOf("m1", ""), listOf("m1", "x".repeat(5000)), listOf(9223372036854775807L), listOf(9.223372036854775807E18), listOf(listOf(1)), listOf(null), listOf(null, null),
            listOf(java.time.LocalDate.of(2020, 1, 1)), listOf("m1", java.time.LocalDate.of(2020, 1, 1)), listOf(1.0, Double.NaN), listOf(Double.POSITIVE_INFINITY))) {
            assertFalse(indexedIn(sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", list)), "$list")
        }
        for (cypher in listOf(
            "MATCH (n:Msg) WHERE NOT n.id IN \$l RETURN n",
            "MATCH (n:Msg) WHERE n.id IN \$l OR n.x = 1 RETURN n",
            "MATCH (n:Msg) WHERE n.id IN \$l XOR n.x = 1 RETURN n",
            "MATCH (n:Msg) WHERE CASE WHEN n.id IN \$l THEN true ELSE false END RETURN n",
            "MATCH (m:Msg) WHERE EXISTS { MATCH (n:Msg) WHERE n.id IN \$l } RETURN m",
            "MATCH (n:Msg) WHERE all(x IN [1] WHERE n.id IN \$l) RETURN n",
            "MATCH (n:Msg) WITH n WHERE n.id IN \$l RETURN n",
            "MATCH (p:Msg) WITH count(p) AS c MATCH (n:Msg) WHERE n.id IN \$l RETURN n, c",
            "MATCH (n) WHERE n.id IN \$l RETURN n",
        )) assertFalse(indexedIn(sql(cypher, listOf("m1"))), cypher)
    }

    /** The node is then read through the index, its labels tested by their text, as for an equality (OracleWhereIndexTest). */
    @Test
    fun `the node is read through the index, its labels tested by their text`() {
        val read = sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", listOf("m1", "m2"))
        assertFalse("WHERE JSON_EXISTS(n" in read, read)
        assertTrue("WHERE INSTR(" in read, read)
        // Not where no index's test is written.
        assertTrue("WHERE JSON_EXISTS(n" in sql("MATCH (n:Msg) WHERE n.id IN \$l RETURN n", listOf("m1", 2)))
    }
}
