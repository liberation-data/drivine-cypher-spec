package org.drivine.cypher.spec

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.drivine.cypher.SqliteStore
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each step of the spec's `vector.yaml` gives on SQLite through each index's side table what it gives through each node's
 * JSON, every float within 1e-6, as the file compares them, before the side tables' catch-up and after it
 * (liberation-data/drivine-cypher-spec#834). Each library's runner holds the JSON's to Neo4j's rows.
 */
class VectorSpecSideTableTest {
    private val yaml = ObjectMapper(YAMLFactory()).enable(DeserializationFeature.USE_LONG_FOR_INTS)
    private val spec: JsonNode = yaml.readTree(requireNotNull(javaClass.getResource("/cypher/vector.yaml")))
    private val indexes = spec["indexes"].map { index ->
        VectorIndexSpec(index["label"].asText(), index["properties"][0].asText(), index["options"]["dimensions"].asInt(),
            SimilarityFunction.valueOf(index["options"]["similarity"].asText()), index["name"].asText())
    }
    private val ddl = SqliteDdl("g")
    private val tables = indexes.associate { it.effectiveName to ddl.vectors(it.label, it.property) }

    private fun store(sideTables: Boolean, caughtUp: Boolean = false) = SqliteStore(indexes, vectorTables = if (sideTables) tables else emptyMap()).also { store ->
        store.run(spec["graph"].asText()).also { require(!it.startsWith("fails")) { it } }
        if (sideTables) {
            indexes.forEach { index -> ddl.createIndex(index, null).forEach { store.sql((it as DdlStatement.Text).statement) } }
            if (caughtUp) indexes.forEach { index ->
                SqliteSql.vectorCatchUp(ddl.nodes, tables.getValue(index.effectiveName), index.label, index.property, index.dimensions).forEach { store.sql(it) }
            }
        }
    }

    /** [a] and [b], rows as JSON text, alike: each number within 1e-6, all else equal. */
    private fun alike(a: JsonNode, b: JsonNode): Boolean = when {
        a.isNumber && b.isNumber -> kotlin.math.abs(a.asDouble() - b.asDouble()) <= 1e-6
        a.isArray && b.isArray -> a.size() == b.size() && a.zip(b).all { (x, y) -> alike(x, y) }
        a.isObject && b.isObject -> a.fieldNames().asSequence().toSet() == b.fieldNames().asSequence().toSet() && a.fieldNames().asSequence().all { alike(a[it], b[it]) }
        else -> a == b
    }

    @Test
    fun `each step gives through the side tables what it gives through the JSON`() {
        val mapper = ObjectMapper()
        for (caughtUp in listOf(false, true)) {
            val byJson = store(sideTables = false)
            val bySide = store(sideTables = true, caughtUp = caughtUp)
            var compared = 0
            var failed = 0
            spec["cases"].forEach { case -> case["steps"].forEachIndexed { i, step ->
                val parameters = step["parameters"]?.let { mapper.convertValue(it, Map::class.java) as Map<String, Any?> } ?: emptyMap()
                val where = "${case["name"].asText()}, step ${i + 1}, caught up: $caughtUp"
                // A step that fails fails through the side tables too: a vector of another size, of zeros or of text.
                if (step["error"]?.asBoolean() == true) {
                    assertTrue(bySide.run(step["cypher"].asText(), parameters).startsWith("fails"), where)
                    failed++
                    return@forEachIndexed
                }
                if (step["rows"] == null) return@forEachIndexed
                val json = byJson.run(step["cypher"].asText(), parameters)
                if (json.startsWith("fails")) return@forEachIndexed
                val side = bySide.run(step["cypher"].asText(), parameters)
                assertTrue(alike(mapper.readTree(json), mapper.readTree(side)), "$where\nJSON: $json\nside: $side")
                compared++
            } }
            assertTrue(compared > 10, "compared $compared steps")
            assertTrue(failed > 5, "failed $failed steps")
            byJson.close(); bySide.close()
        }
    }

    @Test
    fun `a query vector worked out as the statement runs, of another size or of no length, fails through the side tables as through the JSON`() {
        for (caughtUp in listOf(false, true)) {
            val byJson = store(sideTables = false)
            val bySide = store(sideTables = true, caughtUp = caughtUp)
            for (id in listOf("e", "z")) {
                val cypher = "MATCH (q:Chunk {id: '$id'}) CALL db.index.vector.queryNodes('chunk_cos', 2, q.embedding) YIELD node, score RETURN node.id, score"
                val json = byJson.run(cypher)
                assertTrue(json.startsWith("fails"), "$id by JSON: $json")
                assertEquals(json, bySide.run(cypher), "$id through the side table, caught up: $caughtUp")
            }
            byJson.close(); bySide.close()
        }
    }
}
