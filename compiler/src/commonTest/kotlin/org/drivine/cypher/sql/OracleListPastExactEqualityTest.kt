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
 * Oracle's `=`, `<>` and `IN` of a list or a map that may hold a whole number past 2^53, by each number's exact value, as
 * Neo4j compares an integer and such a float, at any depth: `[2^60]` is equal to `[2^60 as a float]`
 * (drivine-cypher-spec#684). JSON compares a float as its shortest decimal, so it found the two unequal, and the walk that
 * compares each number exactly ran only where JSON found the two equal. queries.yaml's "A list or a map written holding an
 * integer and a whole float past 2^53" and writes.yaml's "A list or a map holding an integer and a whole float past 2^53,
 * equal as Neo4j finds them" pin the answers; this pins where Oracle asks JSON first and where the walk alone decides.
 */
@OptIn(DrivineInternalApi::class)
class OracleListPastExactEqualityTest {

    private fun oracle(cypher: String, parameters: Map<String, Any?> = emptyMap()): String =
        (CypherCompiler.compile(Store.ORACLE, GraphOptions("g"), cypher, parameters) as Compiled).sql

    /** Whether [sql] walks two values by the store's function only where JSON finds them equal first. */
    private fun jsonFirst(sql: String) =
        sql.contains(") THEN FALSE WHEN INSTR(JSON_SERIALIZE(") || sql.contains("NOT IN ('array', 'object') THEN TRUE")

    private fun walks(sql: String) = sql.contains("g_nulls_equal(")

    private val twoTo60 = 1152921504606846976L

    @Test
    fun besideAListOrAMapThatMayHoldAWholeNumberPast2To53TheWalkAloneDecides() {
        for (sql in listOf(
            oracle("RETURN [1152921504606846976] = [1152921504606846976.0]"),
            oracle("RETURN {a: {b: 1152921504606846976}} = {a: {b: 1152921504606846976.0}}"),
            oracle("RETURN [1, [1152921504606846976]] <> [1, [1152921504606846976.0]]"),
            oracle("MATCH (n:T) WHERE n.l = [-1152921504606846976] RETURN n"),
            oracle("WITH [-1152921504606846976] AS a RETURN a = [-1152921504606846976.0]"),
            oracle("MATCH (n:T) WITH collect(n.x) AS c MATCH (m:T) WHERE m.l = c RETURN m"),
            oracle("MATCH (n:T) WHERE n.l = [1152921504606846976] RETURN n"),
            oracle("MATCH (n:T) WHERE n.l IN [[1152921504606846976], [1]] RETURN n"),
            oracle("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to listOf(twoTo60.toDouble()))),
            oracle("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to mapOf("a" to listOf(twoTo60)))),
            oracle("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(twoTo60)))),
            oracle("MATCH (n:T) RETURN {x: n.l} = {x: [1152921504606846976]}"),
            oracle("UNWIND [[1152921504606846976], [1]] AS l RETURN l = [1152921504606846976.0]"),
        )) {
            assertTrue(walks(sql), sql)
            assertFalse(jsonFirst(sql), sql)
        }
    }

    @Test
    fun aListOrAMapWithNoNumberPast2To53OrOfNoKindKnownIsComparedAsJsonFirst() {
        for (sql in listOf(
            oracle("MATCH (n:T) WHERE n.l = [1] RETURN n"),
            oracle("MATCH (n:T) WHERE n.l = [1.5, 9007199254740991] RETURN n"),
            oracle("MATCH (n:T) WHERE n.l IN [[1], [2.5]] RETURN n"),
            oracle("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to listOf(1L, 2.5))),
            oracle("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(1L)))),
            // Two properties: no kind known as the statement compiles (#684's remainder).
            oracle("MATCH (a:T), (b:T) WHERE a.l = b.l RETURN a"),
            // A key is no number, whatever its digits.
            oracle("MATCH (n:T) WHERE n.m = {k1152921504606846976: 1} RETURN n"),
        )) {
            assertTrue(walks(sql), sql)
            assertTrue(jsonFirst(sql), sql)
        }
    }

    @Test
    fun aSideNotKnownToBeAListOrAMapIsTestedForOneBeforeTheWalk() {
        val sql = oracle("MATCH (n:T) WHERE n.l = [1152921504606846976] RETURN n")
        assertTrue(sql.contains("NOT IN ('array', 'object') THEN "), sql)
    }

    @Test
    fun aTextOfDigitsPast2To53IsNoNumberPast2To53() {
        val sql = oracle("MATCH (n:T) WHERE n.l = ['1152921504606846976', 1] RETURN n")
        assertTrue(walks(sql), sql)
        assertTrue(jsonFirst(sql), sql)
    }

    @Test
    fun aListOfListsGivenHoldingOnePastExactIsWalkedAlone() {
        val sql = oracle("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(1L), listOf(twoTo60))))
        assertTrue(walks(sql), sql)
        assertFalse(jsonFirst(sql), sql)
    }

    @Test
    fun aListWrittenOfAValueReadAsTheStatementRunsMayHoldOne() {
        val sql = oracle("MATCH (n:T) WHERE n.l = [n.x] RETURN n")
        assertTrue(walks(sql), sql)
        assertFalse(jsonFirst(sql), sql)
    }

    @Test
    fun aLongTextWrittenIsNotReadForANumberAndMayHoldOne() {
        val long = "a".repeat(5000)
        val sql = oracle("MATCH (n:T) WHERE n.l = ['$long', 1] RETURN n")
        assertTrue(sql.contains("TO_CLOB("), "a text past 4,000 bytes is written in TO_CLOB pieces")
        assertFalse(jsonFirst(sql), sql)
    }

    @Test
    fun theWalkKeysTheFloat2To63AsLongMax() {
        // Neo4j finds [Long max] equal to [the float 2^63], as it casts the float to a long, which saturates there.
        assertTrue(OracleCypherCompiler.nullsEqualFunction("f").contains("IF NOT a.is_Number THEN RETURN CASE WHEN d = 9223372036854775808 THEN -1 ELSE 0 END; END IF;"))
        val sql = oracle("RETURN [9223372036854775807] = [9223372036854775808.0]")
        assertTrue(walks(sql), sql)
        assertFalse(jsonFirst(sql), sql)
    }
}
