package org.drivine.cypher

import org.drivine.cypher.json.CypherJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * On SQLite, `toFloat()` of a plain decimal of more than 17 digits reads the double Java's
 * `Double.parseDouble` gives, as Neo4j does (#635): SQLite's `CAST` rounds such a decimal near a halfway point between two
 * doubles to the one beside it, where it reads a decimal of 17 digits or fewer as Java does. The host's `drivine_to_float`
 * reads the longer ones.
 */
class SqliteLongDecimalTest {

    /** Each text, just past or short of a halfway point, as Java reads it: what `CAST` gave is beside it for the first, third and fifth. */
    private val texts = listOf(
        "1.00000000000000011102230246251565404236316680908203126",
        "1.00000000000000011102230246251565404236316680908203124",
        "-1.00000000000000011102230246251565404236316680908203126",
        "0.99999999999999999999",
        " 9007199254740993.00000000000000000001 ",
        "0.000000000000000000001",
    )

    private fun double(json: String) = CypherJson.readTree(json).asText().toDouble()

    @Test
    fun `toFloat of a decimal of many digits is the double Java reads, given, written and stored`() {
        SqliteStore().use { store ->
            for (text in texts) {
                val java = text.trim().toDouble()
                assertEquals(java, double(store.rows("RETURN toFloat(\$s)", mapOf("s" to text)).single()), text)
                assertEquals(java, double(store.rows("RETURN toFloat('$text')").single()), text)
            }
            store.run("UNWIND \$l AS s CREATE (:D {s: s})", mapOf("l" to texts))
            val stored = store.rows("MATCH (n:D) RETURN [n.s, toFloat(n.s)]").map { CypherJson.readTree(it) }
            assertEquals(texts.size, stored.size)
            for (row in stored) assertEquals(row[0]!!.asText().trim().toDouble(), row[1]!!.asText().toDouble(), row[0]!!.asText())
        }
    }

    @Test
    fun `a decimal of many digits past a double's range is an infinity and one below it zero, as Java reads it, NaN given or not`() {
        val texts = listOf("1" + "0".repeat(400), "-1" + "0".repeat(400), "123456789012345678e400", "-12345678901234567.8e999999999999",
            "123456789012345678e-400", "0.000000000000000000", "1234567890123456789.")
        SqliteStore().use { store ->
            for (text in texts) {
                assertEquals(text.toDouble(), double(store.rows("RETURN toFloat(\$s)", mapOf("s" to text)).single()), text)
                val nan = CypherJson.readTree(store.rows("RETURN [toFloat(\$s), 0.0 / 0.0]", mapOf("s" to text)).single())
                assertEquals(text.toDouble(), nan[0]!!.asText().toDouble(), text)
            }
        }
    }

    @Test
    fun `a decimal just past or short of a halfway point is read as Java reads it, at any exponent`() {
        val random = Random(635)
        val texts = generateSequence { Double.fromBits(random.nextLong() and Long.MAX_VALUE) }
            .filter { it.isFinite() && Math.nextUp(it).isFinite() }
            .take(500)
            .flatMap { d ->
                val half = BigDecimal(d).add(BigDecimal(Math.nextUp(d))).divide(BigDecimal(2))
                listOf(half.add(half.ulp()), half.subtract(half.ulp())).map { if (random.nextBoolean()) it.toString() else it.toPlainString() }
            }
            .toList()
        SqliteStore().use { store ->
            val got = store.rows("UNWIND \$l AS s RETURN toFloat(s)", mapOf("l" to texts)).map(::double)
            val wrong = texts.zip(got).filter { (text, value) -> text.toDouble() != value }
            assertEquals(emptyList(), wrong.take(3), "${wrong.size} of ${texts.size} read unlike Java")
        }
    }
}
