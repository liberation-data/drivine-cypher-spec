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
 * Oracle reads an item taken out of another value by a number only where it is a list: its lax JSON path reads a map as a
 * list of one, so `l[i][0]` of a map gave the map itself, where the other SQL stores give null (drivine4j#698).
 * queries.yaml's "A map, a node or a list read by a key of another kind" pins the answers on each store; this pins where
 * Oracle's test is written.
 */
@OptIn(DrivineInternalApi::class)
class OracleItemOfItemTest {

    private fun sql(store: Store, cypher: String): String =
        CypherCompiler.compile(store, GraphOptions("g"), cypher, emptyMap()).let { (it as? Compiled)?.sql ?: error("$store: $cypher: $it") }

    /** Oracle's test that an item of an item is a list before it is read by a number. */
    private val listTested = Regex("'\\$\\.type\\(\\)'\\) = 'array' THEN ")

    @Test
    fun oracleReadsAnItemOfAnItemByANumberOnlyWhereItIsAList() {
        // A number written, and a key the row gives: both read the item of the item only where it is a list.
        for (cypher in listOf(
            "UNWIND [0, 1] AS i WITH [{a: 1}, [5, 6]] AS l, i RETURN l[i][0]",
            "UNWIND [0, 1] AS i WITH [{a: 1}, [5, 6]] AS l, i RETURN l[i][i]",
        )) {
            sql(Store.ORACLE, cypher).let { assertTrue(listTested.containsMatchIn(it), "$cypher: $it") }
        }
        // An item of a list the statement makes a list of lists needs no test.
        assertFalse(listTested.containsMatchIn(sql(Store.ORACLE, "WITH [[5, 6]] AS l RETURN l[0][0]")))
    }
}
