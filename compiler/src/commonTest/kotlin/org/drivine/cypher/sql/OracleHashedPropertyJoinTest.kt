package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Oracle joins two nodes whose properties a statement finds equal by a hash of their keys: it joined each node of the one with
 * each of the other, `MATCH (a:T), (b:U) WHERE a.k = b.k` taking 104 s over 10,000 nodes each, and 0.14 s hashed
 * (drivine-cypher-spec#602). writes.yaml pins what each such comparison finds; this pins where the hashed join is written.
 */
@OptIn(DrivineInternalApi::class)
class OracleHashedPropertyJoinTest {

    private fun oracle(cypher: String, options: GraphOptions = GraphOptions("g")) =
        (CypherCompiler.compile(Store.ORACLE, options, cypher, emptyMap()) as Compiled).sql

    private fun hashed(sql: String) = Regex("""USE_HASH\(n\d+ n\d+\)""").containsMatchIn(sql)

    @Test
    fun aConditionThatFindsTwoNodesPropertiesEqualJoinsThemByAHash() {
        for (cypher in listOf(
            "MATCH (a:T), (b:U) WHERE a.k = b.k RETURN count(*)",
            "MATCH (a:T), (b:U) WHERE b.k = a.k AND a.x > 1 RETURN count(*)",
            "MATCH (a:T) MATCH (b:U {k: a.k}) RETURN count(*)",
        )) {
            val sql = oracle(cypher)
            assertTrue(hashed(sql), sql)
            // By the keys each side has of its own, each null where its value is.
            assertTrue(sql.contains("<> 'z' THEN"), sql)
        }
    }

    @Test
    fun noOtherComparisonIsJoinedSo() {
        for (cypher in listOf(
            // A value the statement returns, which keeps no row.
            "MATCH (a:T), (b:U) RETURN a.k = b.k",
            // One the row need not pass: under a NOT, an OR or a CASE.
            "MATCH (a:T), (b:U) WHERE NOT (a.k = b.k) RETURN count(*)",
            "MATCH (a:T), (b:U) WHERE a.k = b.k OR a.x = 1 RETURN count(*)",
            "MATCH (a:T), (b:U) WHERE CASE WHEN a.k = b.k THEN true ELSE false END RETURN count(*)",
            // One node's two properties, and a property and an unwound row's item.
            "MATCH (a:T) WHERE a.k = a.j RETURN a",
            "UNWIND [1, 2] AS k MATCH (a:T) WHERE a.k = k RETURN a",
        )) {
            val sql = oracle(cypher)
            assertFalse(hashed(sql), sql)
            assertFalse(sql.contains("<> 'z' THEN"), sql)
        }
    }

    @Test
    fun aPropertyAnIndexAnswersIsFoundByItsKeyNotHashed() {
        val sql = oracle("MATCH (a:T) MATCH (b:U {k: a.k}) RETURN count(*)", GraphOptions("g", indexedProperties = setOf("U" to "k")))
        assertFalse(hashed(sql), sql)
        assertFalse(sql.contains("<> 'z' THEN"), sql)
    }
}
