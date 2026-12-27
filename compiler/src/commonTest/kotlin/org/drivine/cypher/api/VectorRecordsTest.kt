package org.drivine.cypher.api

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.MAX_DEPTH
import org.drivine.cypher.json.ObjectNode
import org.drivine.cypher.number.oracleFile
import org.drivine.cypher.number.target
import org.drivine.schema.VectorIndexSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The read and parse of a graph's vector index records for a compiled `db.index.vector.queryNodes`
 * ([VectorSearch.records], [VectorSearch.parseRecords]), against `store.yaml`'s `vectorRecords` on every target, through the
 * Kotlin API and the JSON entry (`vectorRecords`, [VectorJson]): each store's read as it pins it, byte for byte, and each case's
 * rows parsed into what it gives (liberation-data/drivine-cypher-spec#991).
 */
@OptIn(org.drivine.DrivineInternalApi::class)
class VectorRecordsTest {

    private val store: JsonNode = CypherJson.readTree(oracleFile("store.json"))
    private val section = store["vectorRecords"]!!
    private val graph = store["graph"]!!.textValue()!!

    private fun json(value: Any?) = CypherJson.writeValueAsString(CypherJson.valueToTree(value))

    private fun answer(request: String): JsonNode = CypherJson.readTree(CompileJson.compile(request))

    private fun text(node: JsonNode?): String? = node?.takeUnless { it.isNull }?.textValue()

    /** An index as a case or the JSON answer writes it: `{name?, label, property, dimensions, similarity}`, compared as text. */
    private fun entry(node: JsonNode): Map<String, String?> = mapOf(
        "name" to text(node["name"]), "label" to text(node["label"]), "property" to text(node["property"]),
        "dimensions" to node["dimensions"]!!.longValue().toString(), "similarity" to text(node["similarity"]),
    )

    private fun entry(index: VectorIndexSpec): Map<String, String?> = mapOf(
        "name" to index.name, "label" to index.label, "property" to index.property,
        "dimensions" to index.dimensions.toString(), "similarity" to index.similarity.name,
    )

    /** Entries compared by name, an entry's own or its default, in any order, as the compiler finds an index by its name. */
    private fun byName(entries: List<Map<String, String?>>): List<Map<String, String?>> =
        entries.sortedBy { it["name"] ?: "${it["label"]}_${it["property"]}_vector" }

    private fun tables(node: JsonNode): Map<String, String?> = (node as ObjectNode).properties().associate { (k, v) -> k to v.textValue() }

    @Test
    fun eachStoresReadIsTheOneStoreYamlPins() {
        val pinned = section["stores"] as ObjectNode
        assertEquals(setOf("postgres", "oracle", "sqlite"), pinned.fieldNames().asSequence().toSet())
        for (store in SearchStore.entries) {
            val read = VectorSearch.records(store, GraphOptions(graph))
            val got = answer("{\"store\": ${json(store.id)}, \"graph\": {\"name\": ${json(graph)}}, \"vectorRecords\": {}}")
            val pin = pinned[store.id]
            if (pin == null) {
                assertNull(read, "${store.id}: no read on a graph engine")
                assertEquals("{\"made\":null,\"madeParameters\":[],\"records\":null}", CompileJson.compile("{\"store\": ${json(store.id)}, \"vectorRecords\": {}}"))
                continue
            }
            assertEquals(pin["made"]!!.textValue(), read!!.made, "on $target, ${store.id}: made")
            assertEquals(pin["madeParameters"]!!.map { it.textValue() }, read.madeParameters, "on $target, ${store.id}: madeParameters")
            assertEquals(pin["records"]!!.textValue(), read.records, "on $target, ${store.id}: records")
            assertEquals(read.made, got["made"]!!.textValue(), store.id)
            assertEquals(read.madeParameters, got["madeParameters"]!!.map { it.textValue() }, store.id)
            assertEquals(read.records, got["records"]!!.textValue(), store.id)
        }
    }

    @Test
    fun eachCasesRowsGiveItsIndexesTablesAndWarnings() {
        val cases = section["cases"]!!.toList()
        assertTrue(cases.size >= 87, "store.yaml has ${cases.size} vectorRecords cases")
        cases.forEachIndexed { i, case ->
            val name = "on $target, ${case["name"]!!.textValue()}"
            // Each case under a graph name of its own, as a warning is said once for each graph, index and similarity.
            val graph = "records_$i"
            val rows = case["rows"]!!
            val expectedIndexes = byName(case["vectorIndexes"]!!.map(::entry))
            val expectedTables = tables(case["vectorTables"]!!)
            val expectedWarnings = case["warnings"]!!.map { it.textValue()!!.replace("{graph}", graph) }
            // Through the Kotlin API.
            val parsed = VectorSearch.parseRecords(graph, rows.map { row ->
                VectorRecord(text(row["name"]), text(row["label"]), text(row["properties"]), text(row["details"]), text(row["table"]))
            })
            assertEquals(expectedIndexes, byName(parsed.vectorIndexes.map(::entry)), "$name: vectorIndexes")
            assertEquals(parsed.vectorIndexes.size, parsed.vectorIndexes.map { it.effectiveName }.toSet().size, "$name: each name once")
            assertEquals(expectedTables, parsed.vectorTables, "$name: vectorTables")
            assertEquals(expectedWarnings, parsed.warnings, "$name: warnings")
            // Through the JSON entry, on each SQL store: the same.
            for (store in listOf("postgres", "oracle", "sqlite")) {
                val got = answer("{\"store\": \"$store\", \"graph\": {\"name\": \"$graph\"}, \"vectorRecords\": {\"rows\": ${CypherJson.writeValueAsString(rows)}}}")
                assertEquals(expectedIndexes, byName(got["vectorIndexes"]!!.map(::entry)), "$name, $store over JSON: $got")
                assertEquals(expectedTables, tables(got["vectorTables"]!!), "$name, $store over JSON")
                assertEquals(expectedWarnings, got["warnings"]!!.map { it.textValue() }, "$name, $store over JSON")
            }
        }
    }

    @Test
    fun theParsedIndexesAreTheCompileRequestsGraphAsTheyAre() {
        // An unnamed record's index has no name in the answer, and a compile request takes the answer's indexes and tables as its graph's.
        val rows = "[{\"name\": null, \"label\": \"Doc\", \"properties\": \"[\\\"embedding\\\"]\", \"details\": \"{\\\"dimensions\\\": 2, \\\"aliases\\\": [\\\"\$odd\\\"]}\", \"table\": \"g_v\"}]"
        val got = CompileJson.compile("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"vectorRecords\": {\"rows\": $rows}}")
        assertEquals(
            "{\"vectorIndexes\":[{\"label\":\"Doc\",\"property\":\"embedding\",\"dimensions\":2,\"similarity\":\"COSINE\"}," +
                "{\"name\":\"\$odd\",\"label\":\"Doc\",\"property\":\"embedding\",\"dimensions\":2,\"similarity\":\"COSINE\"}]," +
                "\"vectorTables\":{\"Doc_embedding_vector\":\"g_v\",\"\$odd\":\"g_v\"},\"warnings\":[]}",
            got,
        )
        // A record that names itself its default keeps its name: left out only where the record names none.
        assertEquals(
            "{\"vectorIndexes\":[{\"name\":\"Doc_embedding_vector\",\"label\":\"Doc\",\"property\":\"embedding\",\"dimensions\":2,\"similarity\":\"COSINE\"}],\"vectorTables\":{},\"warnings\":[]}",
            CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"vectorRecords\": {\"rows\": [{\"name\": \"Doc_embedding_vector\", \"label\": \"Doc\", \"properties\": \"[\\\"embedding\\\"]\", \"details\": \"{\\\"dimensions\\\": 2}\"}]}}"),
        )
        val tree = CypherJson.readTree(got)
        for (index in listOf("Doc_embedding_vector", "\$odd")) {
            val compiled = CompileJson.compile(
                "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\", \"vectorIndexes\": ${CypherJson.writeValueAsString(tree["vectorIndexes"]!!)}, " +
                    "\"vectorTables\": ${CypherJson.writeValueAsString(tree["vectorTables"]!!)}}, " +
                    "\"cypher\": \"CALL db.index.vector.queryNodes('$index', 2, [1.0, 0.0]) YIELD node, score RETURN score\"}",
            )
            assertTrue(CypherJson.readTree(compiled)["sql"]?.textValue()?.contains("g_v") == true, "$index: $compiled")
        }
    }

    @Test
    fun aRequestThatIsNoRequestIsRefused() {
        fun error(request: String) = answer(request)["error"]?.textValue()
        val shape = "A request's vectorRecords rows are"
        for ((records, said) in listOf(
            "[]" to "vectorRecords is {} to read",
            "null" to "vectorRecords is {} to read",
            "{\"rows\": [], \"other\": 1}" to "gives nothing but its rows",
            "{\"rows\": {}}" to shape,
            "{\"rows\": null}" to shape,
            "{\"rows\": [null]}" to shape,
            "{\"rows\": [{\"details\": {\"dimensions\": 3}}]}" to shape,
            "{\"rows\": [[]]}" to shape,
            "{\"rows\": [{\"name\": 1}]}" to shape,
            "{\"rows\": [{\"label\": \"A\", \"column\": \"x\"}]}" to shape,
        )) {
            val got = error("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"vectorRecords\": $records}")
            assertTrue(got != null && said in got, "$records: $got")
        }
        assertTrue(error("{\"store\": \"sqlite\", \"vectorRecords\": {}}")!!.contains("graph"), "a SQL store's read names its graph")
        assertTrue(error("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"vectorRecords\": {}, \"vector\": {}}")!!.contains("vectorRecords"))
        // A row of no columns is a record of nothing: left out, and holding no name.
        assertEquals(
            "{\"vectorIndexes\":[],\"vectorTables\":{},\"warnings\":[]}",
            CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"vectorRecords\": {\"rows\": [{}]}}"),
        )
    }

    @Test
    fun aSizesTextIsReadExactlyHoweverItsDigitsAndExponentAreWritten() {
        fun size(given: String) = VectorSearch.parseRecords("g", listOf(VectorRecord(null, "Doc", "[\"e\"]", "{\"dimensions\": $given}")))
            .vectorIndexes.singleOrNull()?.dimensions
        // Text of a number, in ASCII digits: leading zeros, a point with no digits after it, an exponent signed or of
        // leading zeros, and digits that only the exponent makes whole or brings into range.
        for ((text, dimensions) in listOf(
            "03" to 3, "0003.000" to 3, "3.e0" to 3, "+.3E+1" to 3, "3e-0" to 3, "3E0000000000000000000000000000000" to 3,
            "100000000000e-11" to 1, "2147483647000e-3" to 2147483647, "0.000000000000000000003e21" to 3, "214748364.7e1" to 2147483647,
        )) assertEquals(dimensions, size("\"$text\""), text)
        // None: no digits, a sign alone, an exponent alone or of no digits, a negative zero, a fraction the exponent
        // leaves, and an exponent past a long's range either way.
        for (text in listOf(
            ".", "+", "-", "e3", "3e", "3e+", "-0", "-0.0", "+-3", "3..0", "0.3e0", "21474836471e-1", "214748364.8e1",
            "1e99999999999999999999", "1e-99999999999999999999", "3e-9223372036854775808",
        )) assertNull(size("\"$text\""), text)
        // Written as a JSON number, the same, read from its text as written and not as a double.
        assertEquals(3, size("0.000000000000000000003e21"))
        assertEquals(2147483647, size("2147483647000e-3"))
        assertNull(size("1e99999999999999999999"))
        assertNull(size("-0"))
    }

    @Test
    fun detailsAreReadAsJsonIsWrittenNoLooserAndNoStricter() {
        fun kept(details: String) = VectorSearch.parseRecords("g", listOf(VectorRecord(null, "Doc", "[\"e\"]", details))).vectorIndexes.map { it.dimensions }
        // Nested at most MAX_DEPTH deep it is JSON, and past it none, as no writer writes such a record: read without
        // recursing as deep, which overflows the stack long before 100000.
        fun nested(depth: Int) = "{\"dimensions\": 3, \"meta\": ${"[".repeat(depth - 1)}${"]".repeat(depth - 1)}}"
        assertEquals(listOf(3), kept(nested(MAX_DEPTH)), "nested $MAX_DEPTH deep")
        for (depth in listOf(MAX_DEPTH + 1, 100_000)) assertEquals(emptyList(), kept(nested(depth)), "nested $depth deep")
        assertEquals(listOf(3), kept(" \t\r\n{\"dimensions\": 3}\n"), "JSON's own whitespace about it")
        // Text that isn't JSON: an object of no keys, so the record is left out.
        for (text in listOf(
            "{\"dimensions\": 3, \"note\": \"a\tb\"}",
            "{\"dimensions\": 3, \"note\": \"a\u0000b\"}",
            "{\"dimensions\": 3, \"note\": \"a\\xb\"}",
            "{\"dimensions\": 3,}",
            "{dimensions: 3}",
            "{'dimensions': 3}",
            "\u00a0{\"dimensions\": 3}",
            "{\"dimensions\": 3} // note",
            "{\"dimensions\": 03}",
            "{\"dimensions\": 3, \"note\": NaN}",
        )) assertEquals(emptyList(), kept(text), text)
    }
}
