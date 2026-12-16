package org.drivine.cypher.sql

import org.drivine.cypher.api.Compiled
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.Refusal
import org.drivine.cypher.api.Store
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A percentile past 0.0 to 1.0 is refused naming it as the JVM writes a float, on every target: Kotlin/Wasm writes `1e7` as
 * `10000000.0` where the JVM writes `1.0E7`, so the TypeScript library worded the refusal unlike drivine4j and drivine-python.
 */
class PercentileRefusalTextTest {

    @Test
    fun aPercentilePastTheRangeIsNamedAsTheJvmWritesIt() {
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            assertEquals(
                "percentileCont() takes a percentile from 0.0 to 1.0, not 1.0E7, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileCont(n.born, 1e7)"), "$store",
            )
            assertEquals(
                "percentileDisc() takes a percentile from 0.0 to 1.0, not 1.1, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileDisc(n.born, 1.1)"), "$store",
            )
            assertEquals(
                "percentileCont() takes a percentile from 0.0 to 1.0, not 1000, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileCont(n.born, 1000)"), "$store",
            )
            // One a parameter gives is tested as the statement runs, as Neo4j tests it as a row is read (drivine-cypher-spec#784).
            assertEquals(null, refusal(store, "MATCH (n) RETURN percentileCont(n.born, \$p)", mapOf("p" to 1e7)), "$store")
        }
    }

    /**
     * A percentile of NaN, given or written, is taken, as Neo4j takes it, casting its places to `int`, NaN to 0: it was refused
     * as the statement compiled. Postgres worked a written one out for each row, as an aggregate's argument, and refused it
     * as one each row works out. One given as a text or a truth value is refused, over no rows too, as Neo4j refuses it.
     */
    @Test
    fun aPercentileOfNaNIsTakenAndOneOfAnotherKindRefused() {
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            assertEquals(null, refusal(store, "UNWIND [1, 2, 3] AS x RETURN percentileDisc(x, \$p) AS d, percentileCont(x, \$p) AS c", mapOf("p" to Double.NaN)), "$store")
            assertEquals(null, refusal(store, "UNWIND [1, 2, 3] AS x RETURN percentileDisc(x, 0.0 / 0.0) AS d, percentileCont(x, 0.0 / 0.0) AS c"), "$store")
            assertEquals(
                "percentileDisc() takes a number, not a text, as in Neo4j.",
                refusal(store, "UNWIND [] AS x RETURN percentileDisc(x, \$t) AS d", mapOf("t" to "0.5")), "$store",
            )
            assertEquals(
                "percentileCont() takes a number, not a truth value, as in Neo4j.",
                refusal(store, "UNWIND [] AS x RETURN percentileCont(x, \$b) AS c", mapOf("b" to true)), "$store",
            )
        }
    }

    /** A negated literal is refused with its sign, where its operand alone was checked: `-2` was named `2`, and `-0.5` let through. */
    @Test
    fun aNegatedPercentileIsRefusedWithItsSign() {
        for (store in listOf(Store.POSTGRES, Store.ORACLE, Store.SQLITE)) {
            assertEquals(
                "percentileCont() takes a percentile from 0.0 to 1.0, not -2, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileCont(n.born, -2)"), "$store",
            )
            assertEquals(
                "percentileDisc() takes a percentile from 0.0 to 1.0, not -0.5, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileDisc(n.born, -0.5)"), "$store",
            )
            assertEquals(
                "percentileCont() takes a percentile from 0.0 to 1.0, not -1.0E7, as in Neo4j.",
                refusal(store, "MATCH (n) RETURN percentileCont(n.born, -1e7)"), "$store",
            )
        }
    }

    private fun refusal(store: Store, cypher: String, parameters: Map<String, Any?> = emptyMap()) = when (val result = CypherCompiler.compile(store, GraphOptions("g"), cypher, parameters)) {
        is Refusal -> result.message
        is Compiled -> null
    }
}
