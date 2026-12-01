package org.drivine.cypher.store

import org.drivine.DrivineInternalApi
import org.drivine.cypher.api.Store
import org.drivine.cypher.CompilerException
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.DoubleNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.sql.CompiledCypher
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * NaN or an infinity that only a host's encoder gives, as it writes an object of the application's, is seen as one given is
 * (#334): a statement that writes it is refused by name on Postgres and SQLite, where Postgres stored the number that stands for
 * it and SQLite a text, and one that reads it is compiled as one given it.
 */
@OptIn(DrivineInternalApi::class)
class EncodedNonFiniteTest {

    private class Reading(val value: Double)
    private class Measured(val value: Double)
    private class Unwritable

    private class Encoder : CypherEncoder {
        var asked = 0
        override fun tree(value: Any?): JsonNode? {
            asked++
            return when (value) {
                is Reading -> DoubleNode(value.value)
                is Measured -> ObjectNode().apply { set<JsonNode>("v", DoubleNode(value.value)) }
                is Unwritable -> throw IllegalArgumentException("no JSON for this")
                else -> null
            }
        }
    }

    private val stores = listOf("postgres", "sqlite", "oracle")

    private fun compile(store: String, cypher: String, parameters: Map<String, Any?>, encoder: CypherEncoder = Encoder()): CompiledCypher = when (store) {
        "postgres" -> PostgresCypherCompiler("g", encoder).compile(cypher, parameters)
        "sqlite" -> SqliteCypherCompiler("g", encoder).compile(cypher, parameters)
        else -> OracleCypherCompiler("g", nullsEqualStored = true, eraStored = true, indexedProperties = emptySet(), encoder = encoder, rowsAsText = false, reencodeJson = false, readsAsText = false, temporalArithmeticStored = true).compile(cypher, parameters)
    }

    private val writes = listOf(
        "CREATE (n:N {x: \$x})", "CREATE (n:N) SET n += {y: \$x}", "MATCH (n:N) SET n.x = \$x", "UNWIND [1] AS i CREATE (:N {x: \$x})",
        "MERGE (n:N {id: 1}) ON CREATE SET n.x = \$x",
    )

    private fun held(value: Double): List<Any> =
        listOf(Reading(value), Measured(value), listOf(Reading(value)), mapOf("a" to listOf(mapOf("b" to Measured(value)))), arrayOf<Any?>(1, Reading(value)))

    @Test
    fun aWriteOfOneIsRefusedAsAWriteOfTheFloatIs() {
        for (cypher in writes) for (float in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            for (store in stores) for (given in held(float)) {
                val refused = runCatching { compile(store, cypher, mapOf("x" to float)) }.exceptionOrNull()
                val problem = runCatching { compile(store, cypher, mapOf("x" to given)) }.exceptionOrNull()
                assertEquals(refused?.message, problem?.message, "$store $cypher $float")
                assertEquals(store == "postgres" || (store == "sqlite" && float.isNaN()), refused is CompilerException, "$store $cypher $float")
            }
        }
    }

    @Test
    fun aValueAStoreHoldsIsBoundAsASaveWritesIt() {
        for (store in stores) for (float in listOf(Double.NaN, Double.POSITIVE_INFINITY, 1.5)) for (given in held(float)) {
            val bound = runCatching { compile(store, writes.first(), mapOf("x" to given)).parameters.values.single() }.getOrNull()
            val saved = runCatching { StoreValues.text(mapOf("x" to given), Store.entries.single { it.id == store }, Encoder(), widen = false) }.getOrNull()
            assertEquals(saved, bound, "$store $float")
        }
    }

    @Test
    fun aReadIsCompiledAsOneGivenTheFloat() {
        for (cypher in listOf("RETURN \$x", "MATCH (n:N) WHERE n.x = \$x RETURN n", "RETURN \$x > 1.0", "MATCH (n:N) WHERE n.x IN [\$x] RETURN n")) for (store in stores) {
            assertTrue(compile(store, cypher, mapOf("x" to Reading(Double.NaN))).nonFinite, "$store $cypher")
            assertEquals(compile(store, "RETURN \$x", mapOf("x" to Double.NaN)).parameters, compile(store, "RETURN \$x", mapOf("x" to Reading(Double.NaN))).parameters, store)
            // One finite compiles as it did, with no test of NaN.
            assertFalse(compile(store, "RETURN \$x", mapOf("x" to Reading(1.5))).nonFinite, store)
        }
    }

    @Test
    fun aMergeOnNaNFailsAsItRunsOnOracleWhichHoldsIt() {
        fun sql(given: Any) = compile("oracle", "MERGE (n:N {x: \$x})", mapOf("x" to given)).sql
        assertEquals(sql(Double.NaN).contains("NaN"), sql(Reading(Double.NaN)).contains("NaN"))
    }

    @Test
    fun aParameterTheStatementNeverReadsMayBeOneTheEncoderCannotWrite() {
        for (store in stores) {
            compile(store, "RETURN 1", mapOf("x" to Unwritable()))
            assertEquals("no JSON for this", assertFailsWith<IllegalArgumentException>(store) { compile(store, "RETURN \$x", mapOf("x" to Unwritable())) }.message)
        }
    }

    @Test
    fun onlyAValueOfTheApplicationsOwnIsAskedOfTheEncoder() {
        val encoder = Encoder()
        val plain = listOf(null, "a", true, 1, 2L, 1.5, 1.5f, listOf(1, mapOf("k" to listOf("b"))), setOf(1), doubleArrayOf(1.0), arrayOf<Any?>(1))
        for (value in plain) assertFalse(StoreValues.holdsNonFinite(value, encoder), "$value")
        for (value in listOf<Any>(Double.NaN, listOf(1, Double.NaN), mapOf("k" to Float.POSITIVE_INFINITY), doubleArrayOf(Double.NaN))) assertTrue(StoreValues.holdsNonFinite(value, encoder), "$value")
        assertEquals(0, encoder.asked)
        assertTrue(StoreValues.holdsNonFinite(listOf(Reading(Double.NaN)), encoder))
        assertTrue(encoder.asked > 0)
    }
}
