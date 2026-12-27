package org.drivine.cypher.api

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.ObjectNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The lookup of a vector index a library runs before its search ([VectorSearch.lookup]), asked of [CompileJson.compile] as a
 * request with `vectorIndex` ([VectorJson]), on each of the six stores: the statement and its parameters, a request that is
 * no request, and one that asks two things (liberation-data/drivine-cypher-spec#987).
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorIndexLookupTest {

    private fun lookup(store: String, index: String, graph: String? = "{\"name\": \"g\"}") =
        CompileJson.compile("{\"store\": \"$store\"${graph?.let { ", \"graph\": $it" } ?: ""}, \"vectorIndex\": $index}")

    private val parameters = "\"parameters\":{\"_cy_vec1\":\"VECTOR_INDEX\",\"_cy_vec2\":\"Doc\",\"_cy_vec3\":\"[\\\"embedding\\\"]\"}"

    @Test
    fun onSqliteTheLookupGivesTheSideTableOnlyWhereEveryObjectItsCreateMakesIsThere() {
        assertEquals(
            "{\"sql\":\"SELECT CASE WHEN object_name IS NOT NULL AND (SELECT count(*) FROM sqlite_master WHERE name IN (c.object_name, " +
                "c.object_name || '_q', c.object_name || '_i', c.object_name || '_d', c.object_name || '_u')) = 5 THEN object_name END AS \\\"table\\\", " +
                "json_extract(details, '\$.dimensions') AS \\\"dimensions\\\" FROM g_schema c " +
                "WHERE kind = \$_cy_vec1 AND label = \$_cy_vec2 AND properties = \$_cy_vec3\",$parameters}",
            lookup("sqlite", "{\"label\": \"Doc\", \"property\": \"embedding\"}"),
        )
    }

    @Test
    fun onPostgresTheLookupGivesTheDimensionsWhereTheIndexIsThere() {
        assertEquals(
            "{\"sql\":\"SELECT CAST(NULL AS text) AS \\\"table\\\", CAST(details ->> 'dimensions' AS integer) AS \\\"dimensions\\\" FROM g_schema " +
                "WHERE kind = \$_cy_vec1 AND label = \$_cy_vec2 AND properties = \$_cy_vec3 AND object_name IS NOT NULL AND to_regclass(object_name) IS NOT NULL\",$parameters}",
            lookup("postgres", "{\"label\": \"Doc\", \"property\": \"embedding\"}"),
        )
    }

    @Test
    fun onOracleTheLookupGivesTheDimensionsWhereTheSideTableIsThere() {
        assertEquals(
            "{\"sql\":\"SELECT CAST(NULL AS VARCHAR2(128)) AS \\\"table\\\", JSON_VALUE(details, '\$.dimensions' RETURNING NUMBER) AS \\\"dimensions\\\" FROM g_schema c " +
                "WHERE kind = \$_cy_vec1 AND label = \$_cy_vec2 AND properties = \$_cy_vec3 AND object_name IS NOT NULL " +
                "AND EXISTS (SELECT 1 FROM user_tables t WHERE t.table_name = UPPER(c.object_name))\",$parameters}",
            lookup("oracle", "{\"label\": \"Doc\", \"property\": \"embedding\"}"),
        )
    }

    @Test
    fun onAGraphEngineThereIsNoLookupAsThereIsNoRecord() {
        for (store in listOf("neo4j", "memgraph", "falkordb")) {
            assertEquals("{\"sql\":null,\"parameters\":{}}", lookup(store, "{\"label\": \"Doc\", \"property\": \"embedding\"}"), store)
            assertEquals("{\"sql\":null,\"parameters\":{}}", lookup(store, "{\"label\": \"Doc\", \"property\": \"embedding\"}", graph = null), store)
            assertNull(VectorSearch.lookup(SearchStore.of(store)!!, GraphOptions(""), "Doc", "embedding"), store)
        }
    }

    @Test
    fun theRecordIsFoundByThePropertysOwnNameAndALabelOfAnyText() {
        // The record holds the property as the user names it, not the key a node's props hold a `$` name at (`$$e`).
        for (store in listOf("postgres", "oracle", "sqlite")) {
            val answer = CypherJson.readTree(lookup(store, "{\"label\": \"It's \\\"Doc\\\"\", \"property\": \"\$e\"}")) as ObjectNode
            assertEquals(
                mapOf("_cy_vec1" to "VECTOR_INDEX", "_cy_vec2" to "It's \"Doc\"", "_cy_vec3" to "[\"\$e\"]"),
                TypedJson.value(answer["parameters"]!!), store,
            )
            // Bound, never written into the statement.
            assertTrue(!answer["sql"]!!.textValue()!!.contains("Doc") && !answer["sql"]!!.textValue()!!.contains("\$e"), "$store: $answer")
        }
    }

    @Test
    fun aLookupRequestThatIsNoRequestSaysWhatItLacks() {
        fun error(message: String) = "{\"error\":${CypherJson.writeValueAsString(message)}}"
        val cases = listOf(
            lookup("postgres", "{\"property\": \"embedding\"}") to "A request's vectorIndex names its label.",
            lookup("postgres", "{\"label\": \"Doc\"}") to "A request's vectorIndex names its property.",
            lookup("postgres", "{\"label\": \"Doc\", \"property\": 1}") to "A request gives property as text.",
            lookup("postgres", "[1]") to "A request's vectorIndex is {\"label\": …, \"property\": …}.",
            lookup("postgres", "{\"label\": \"Doc\", \"property\": \"embedding\"}", graph = null) to "A request gives its graph: {\"name\": …}.",
            lookup("redis", "{\"label\": \"Doc\", \"property\": \"embedding\"}") to "No store redis: postgres, oracle, sqlite, neo4j, memgraph or falkordb.",
        )
        for ((answer, message) in cases) assertEquals(error(message), answer)
        // A request asks one thing: the lookup beside a search, or a full-text index's lookup, is an error.
        for (other in listOf("\"vector\": {}", "\"searchIndex\": {}", "\"cypher\": \"RETURN 1\"")) {
            val request = "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"vectorIndex\": {\"label\": \"Doc\", \"property\": \"embedding\"}, $other}"
            assertEquals(
                error("A request gives one of cypher, search, searchIndex, vector, vectorIndex, vectorRecords, settings, fragment, read, temporalKey, layout, expand, write, rewrite, repairRow, storeStatements, schemaPlan, idSql, migrate, repair and bulkStatements."),
                CompileJson.compile(request), request,
            )
        }
    }
}
