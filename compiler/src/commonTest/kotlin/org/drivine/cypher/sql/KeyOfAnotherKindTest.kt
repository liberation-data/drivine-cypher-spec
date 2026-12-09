package org.drivine.cypher.sql

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A map, a node or a list read by a key that is a truth value, a list or a map, which Neo4j fails, fails as the statement
 * runs where neither is null, by the subject's kind, and Oracle reads an item of an item by a number only where it is a list
 * (drivine4j#698). queries.yaml's "A map, a node or a list read by a key of another kind" pins the answers on each store;
 * this pins where each failure and Oracle's test are written.
 */
@OptIn(DrivineInternalApi::class)
class KeyOfAnotherKindTest {

    private fun sql(store: Store, cypher: String): String = CypherCompiler.compile(store, GraphOptions("g"), cypher, emptyMap()).let { (it as? Compiled)?.sql ?: error("$store: $cypher: $it") }

    /** What a map read by no text fails with (`NUMBER_KEY_OF_MAP`), and a list by no integer (`TEXT_INDEX_OF_LIST`). */
    private val numberKeyOfMap = "is read by a text key, as in Neo4j, not a"
    private val textIndexOfList = "A list is indexed by an integer, as in Neo4j, not a"

    /** Oracle's test that an item of an item is a list before it is read by a number. */
    private val oracleListTested = Regex("'\\$\\.type\\(\\)'\\) = 'array' THEN ")

    @Test
    fun aKeyOfAnotherKindFailsByTheSubjectsKind() {
        for (store in listOf(Store.POSTGRES, Store.SQLITE, Store.ORACLE)) {
            // A map: a truth value fails as a map read by no text.
            sql(store, "UNWIND ['a', true] AS k WITH {a: 1} AS m, k RETURN m[k]").let { sql ->
                assertTrue(numberKeyOfMap in sql && " ELSE CASE WHEN NOT " in sql, "$store: $sql")
                assertFalse(textIndexOfList in sql, "$store: $sql")
            }
            // A list: a key of another kind fails as a list read by no integer.
            sql(store, "UNWIND [0, [0]] AS k WITH [10, 20] AS l, k RETURN l[k]").let { sql ->
                assertTrue(textIndexOfList in sql && " ELSE CASE WHEN NOT " in sql, "$store: $sql")
                assertFalse(numberKeyOfMap in sql, "$store: $sql")
            }
            // A subject whose kind only the row tells: by the kind it turns out.
            sql(store, "UNWIND [{a: 1}, [1]] AS x UNWIND [0, true] AS k RETURN x[k]").let { sql ->
                assertTrue(numberKeyOfMap in sql && textIndexOfList in sql && " ELSE CASE WHEN NOT " in sql, "$store: $sql")
            }
        }
    }

    @Test
    fun anItemOfAnItemReadByAKeyOfAnotherKindIsUntested() {
        for (store in listOf(Store.POSTGRES, Store.SQLITE, Store.ORACLE)) {
            // l is a list, so l[i] reads by a text or a key of another kind fail; the item of it, l[i][k], is read untested.
            val sql = sql(store, "UNWIND [0] AS i UNWIND ['a', true] AS k WITH [{a: 1}] AS l, i, k RETURN l[i][k]")
            assertFalse(numberKeyOfMap in sql, "$store: $sql")
            assertEquals(1, Regex(Regex.escape(" ELSE CASE WHEN NOT ")).findAll(sql).count(), "$store: $sql")
        }
    }

    @Test
    fun oracleReadsAnItemOfAnItemByANumberOnlyWhereItIsAList() {
        // A number written, and a key the row gives: both read the item of the item only where it is a list.
        for (cypher in listOf(
            "UNWIND [0, 1] AS i WITH [{a: 1}, [5, 6]] AS l, i RETURN l[i][0]",
            "UNWIND [0, 1] AS i WITH [{a: 1}, [5, 6]] AS l, i RETURN l[i][i]",
        )) {
            sql(Store.ORACLE, cypher).let { assertTrue(oracleListTested.containsMatchIn(it), "$cypher: $it") }
        }
        // An item of a list the statement makes a list of lists needs no test.
        assertFalse(oracleListTested.containsMatchIn(sql(Store.ORACLE, "WITH [[5, 6]] AS l RETURN l[0][0]")))
    }
}
