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
 * Postgres's `=`, `<>` and `IN` of a list or a map that may hold a whole number past 2^53, by each number's exact value, as
 * Neo4j compares an integer and such a float, at any depth: `[2^60]` is equal to `[2^60 as a float]` (drivine-cypher-spec#596).
 * queries.yaml's "A list or a map written holding an integer and a whole float past 2^53" and writes.yaml's "A list or a map
 * holding an integer and a whole float past 2^53, equal as Neo4j finds them" pin the answers; this pins where Postgres walks
 * the value and where it keeps `jsonb`'s plain `=`.
 */
@OptIn(DrivineInternalApi::class)
class ListPastExactEqualityTest {

    private fun postgres(cypher: String, parameters: Map<String, Any?> = emptyMap()): String =
        (CypherCompiler.compile(Store.POSTGRES, GraphOptions("g"), cypher, parameters) as Compiled).sql

    /** Whether [sql] walks a list or a map for its numbers past 2^53. */
    private fun walks(sql: String) = sql.contains("WITH RECURSIVE ew (res, st)")

    private val twoTo60 = 1152921504606846976L

    @Test
    fun aListOrAMapThatMayHoldAWholeNumberPast2To53IsWalked() {
        for (sql in listOf(
            postgres("RETURN [1152921504606846976] = [1152921504606846976.0]"),
            postgres("RETURN {a: {b: 1152921504606846976}} = {a: {b: 1152921504606846976.0}}"),
            postgres("RETURN [1, [1152921504606846976]] <> [1, [1152921504606846976.0]]"),
            postgres("RETURN [1152921504606846976] IN [[1], [1152921504606846976.0]]"),
            postgres("MATCH (n:T) WHERE n.l = [1152921504606846976] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN [[1152921504606846976], [1]] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to listOf(twoTo60.toDouble()))),
            postgres("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to mapOf("a" to listOf(twoTo60)))),
            postgres("MATCH (n:T) RETURN {x: n.l} = {x: [1152921504606846976]}"),
            postgres("UNWIND \$ls AS l RETURN l = [1152921504606846976.0]", mapOf("ls" to listOf(listOf(twoTo60)))),
        )) assertTrue(walks(sql), sql)
    }

    /**
     * Where neither is known to be a list or a map as the statement compiles, as two properties, or a property and an unwound
     * row, neither is walked: each is compared by its exactJson, as a number is (drivine-cypher-spec#595), and a list or a map
     * as `jsonb`. Walking each on every row passed JIT's thresholds on Postgres, at a cost many times the comparison's
     * (drivine-cypher-spec#697), so two such lists stay compared by their stored decimals until that is settled.
     */
    @Test
    fun valuesOfNoKnownKindAreNotWalked() {
        for (sql in listOf(
            postgres("MATCH (a:T), (b:T) WHERE a.l = b.l RETURN a"),
            postgres("MATCH (a:T), (b:U) WHERE a.k = b.k RETURN count(*)"),
            postgres("UNWIND \$ks AS k MATCH (n:T) WHERE n.k = k RETURN n", mapOf("ks" to listOf(1L))),
            postgres("MATCH (n:T) WHERE n.k = 1152921504606846976 RETURN n"),
            postgres("MATCH (n:T) WHERE n.k = \$g RETURN n", mapOf("g" to twoTo60)),
        )) {
            assertFalse(walks(sql), sql)
            assertFalse(sql.contains("('array', 'object')"), sql)
        }
    }

    /** Beside a list or a map written of literals that holds no whole number past 2^53, `jsonb`'s `=` is Cypher's: as before. */
    @Test
    fun aListOrAMapOfLiteralsWithNoNumberPast2To53KeepsPlainEquality() {
        for (sql in listOf(
            postgres("RETURN [1, 2] = [1.0, 2]"),
            postgres("RETURN {a: 1} = {a: 1.0}"),
            postgres("RETURN [[1, 'a'], {b: true}] = [[1.0, 'a'], {b: true}]"),
            postgres("MATCH (n:T) WHERE n.l = [1] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to listOf(1L, 2.5))),
            postgres("MATCH (n:T) WHERE n.m = {k: 'x'} RETURN n"),
        )) assertFalse(walks(sql), sql)
    }

    /**
     * `IN` a list written or given of lists or maps is walked where one of them holds a whole number past 2^53, or, written, is
     * no constant, whose numbers aren't known as the statement compiles; a list of them that holds none compares as `jsonb`.
     */
    @Test
    fun inAListOfListsIsWalkedOnlyWhereOneMayHoldANumberPast2To53() {
        for (sql in listOf(
            postgres("MATCH (n:T) WHERE n.l IN [[1152921504606846976], [1]] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN [{a: [1152921504606846976.0]}] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN [[1 + 1]] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(twoTo60)))),
            postgres("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(mapOf("a" to twoTo60.toDouble())))),
        )) assertTrue(walks(sql), sql)
        for (sql in listOf(
            postgres("MATCH (n:T) WHERE n.l IN [[1], [2.5]] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN [{a: 'x'}, [1, 2]] RETURN n"),
            postgres("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(1L, 2L)))),
        )) assertFalse(walks(sql), sql)
    }

    /** Only a list or a map whose text has a run of 16 digits, as a number from 2^53 has, is walked as the statement runs. */
    @Test
    fun theWalkIsOnlyTakenPastTheSixteenDigitTest() {
        val sql = postgres("MATCH (n:T) WHERE n.l = [1152921504606846976] RETURN n")
        assertTrue(sql.contains("CASE WHEN (jsonb_typeof((n1.props -> 'l')) IN ('array', 'object') AND strpos(translate(CAST((n1.props -> 'l') AS text), '012345678', '999999999'), '9999999999999999') > 0) THEN (WITH RECURSIVE ew"), sql)
        // Each number found is set in its place as #595's exactJson gives it, and no set-returning function is read (see exactWalk).
        assertTrue(sql.contains("THEN jsonb_set(ew.res, CAST(ewt.p AS text[]), CASE WHEN jsonb_typeof(ewt.v) = 'number'"), sql)
        assertFalse(sql.contains("jsonb_array_elements") || sql.contains("jsonb_each"), sql)
    }

    /** A property's index still answers its `IN` of the value's two spellings, but not alone where the property is such a list or map. */
    @Test
    fun aPropertysIndexAnswersNoListOrMapPast2To53Alone() {
        val sql = postgres("MATCH (n:T) WHERE n.l = [1152921504606846976] RETURN n")
        assertTrue(sql.contains(" OR (jsonb_typeof((n1.props -> 'l')) IN ('array', 'object') AND strpos(translate(CAST((n1.props -> 'l') AS text), '012345678', '999999999'), '9999999999999999') > 0))"), sql)
    }

    /** A negative number written, a minus before a literal, is read as the number it is: `IN` a list of lists holding one is walked. */
    @Test
    fun aNegativeNumberWrittenInAListIsRead() {
        assertTrue(walks(postgres("MATCH (n:T) WHERE n.l IN [[-1152921504606846976], [1]] RETURN n")))
        assertTrue(walks(postgres("MATCH (n:T) WHERE n.l IN [{a: -1152921504606846976.0}] RETURN n")))
        assertFalse(walks(postgres("MATCH (n:T) WHERE n.l IN [[-1], [-2.5]] RETURN n")))
    }

    /** A null in a list is compared by [nullsEqual]'s own walk, whose leaves are compared by their exact value, not walked again. */
    @Test
    fun aNullHoldingListComparesItsLeavesByExactValue() {
        val sql = postgres("MATCH (n:T) WHERE n.l = [null, 1152921504606846976] RETURN n")
        assertTrue(sql.contains("WITH RECURSIVE eqw"), sql)
        // The pair's leaf is compared as jsonEquals does, by exactJson of each, not by a second walk (see leaf).
        val pair = sql.substringAfter("SELECT CASE WHEN eqw.a IS NULL").substringBefore(" AS v FROM eqw")
        assertTrue(pair.contains("eqw.a") && pair.contains("jsonb_typeof(eqw.a) = 'number'") && !pair.contains("WITH RECURSIVE ew"), pair)
    }

    /** `<>` and a map holding a list or a map that is no constant are walked as `=` is; a given list of lists with none past 2^53 is not. */
    @Test
    fun notEqualAndAMapOfNoConstantsAreWalkedAsEqualIs() {
        assertTrue(walks(postgres("RETURN [1152921504606846976] <> [1152921504606846976.0]")))
        assertTrue(walks(postgres("MATCH (n:T) WHERE n.l IN [{a: [n.x]}] RETURN n")))
        assertFalse(walks(postgres("MATCH (n:T) WHERE n.l IN \$gs RETURN n", mapOf("gs" to listOf(listOf(listOf(1L), mapOf("a" to 2.5)))))))
    }

    /** A long text in a list is read without overflowing the stack (a regex did), and a quote doubled in it is one character of it. */
    @Test
    fun aLongOrQuotedTextIsRead() {
        val long = "x".repeat(200_000)
        assertTrue(postgres("RETURN [\"$long\", 1] = [\"$long\", 1.0]").isNotEmpty())
        postgres("RETURN ['it\\'s 1152921504606846976', 1] = ['it\\'s 1152921504606846976', 1.0]").let { assertFalse(walks(it), it.take(600)) }
        postgres("RETURN ['it\\'s', 1152921504606846976] = ['it\\'s', 1152921504606846976.0]").let { assertTrue(walks(it), it.take(600)) }
    }

    /** A list or a map given as an array holds a number past 2^53 as a list does, and is walked; one of none is not. */
    @Test
    fun aGivenArrayIsWalkedAsAListIs() {
        assertTrue(walks(postgres("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to arrayOf<Any?>(twoTo60, 1L)))))
        assertFalse(walks(postgres("MATCH (n:T) WHERE n.l = \$g RETURN n", mapOf("g" to arrayOf<Any?>(1L, 2.5)))))
    }
}
