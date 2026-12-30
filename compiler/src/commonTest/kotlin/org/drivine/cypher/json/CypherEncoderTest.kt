package org.drivine.cypher.json

import org.drivine.cypher.number.target
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A host's [CypherEncoder]: asked before the compiler's own writing of a value, and only by the compiler it is given to. */
class CypherEncoderTest {

    /** An application's type, which the compiler has no JSON for. */
    private class Point(val x: Long, val y: Long)

    private val asked = mutableListOf<Any?>()

    /** A host's tree of a [Point], as `{"x": …, "y": …}`; null for anything else. */
    private val trees = CypherEncoder { value ->
        asked += value
        if (value is Point) ObjectNode().apply { set<JsonNode>("x", LongNode(value.x)); set<JsonNode>("y", LongNode(value.y)) } else null
    }

    /** As [trees], and a host's text of a [Point], `"x,y"`, written apart from its tree. */
    private val texts = object : CypherEncoder by trees {
        override fun text(value: Any?): String? = if (value is Point) "\"${value.x},${value.y}\"" else null
    }

    @Test
    fun theEncodersTreeIsTakenAtTheTopAndInsideAContainer() {
        assertEquals("{\"x\":1,\"y\":2}", CypherJson.writeValueAsString(CypherJson.valueToTree(Point(1, 2), trees)))
        val nested = CypherJson.valueToTree(mapOf("a" to listOf(Point(3, 4), "b")), trees)
        assertEquals("{\"a\":[{\"x\":3,\"y\":4},\"b\"]}", CypherJson.writeValueAsString(nested))
    }

    @Test
    fun aValueTheEncoderLeavesIsTheCompilersOwn() {
        assertEquals("[1,\"b\",2.5]", CypherJson.writeValueAsString(listOf(1, "b", 2.5), encoder = trees))
        assertEquals(listOf<Any?>(listOf(1, "b", 2.5), 1, "b", 2.5), asked)
    }

    /**
     * A 32-bit float is written as the double it widens to, as Neo4j's driver binds it, whatever text a host's encoder has for
     * it: Jackson writes `0.1f` as `0.1`, which SQLite then read as the double 0.1 (#687). Alone, in a list, a map or an array.
     */
    @Test
    fun aFloatIsWrittenAsItsDoubleWhateverTheEncodersText() {
        val floatText = object : CypherEncoder by trees {
            override fun text(value: Any?): String? =
                if (value is Float || value is List<*> || value is Map<*, *> || value is FloatArray || value is Array<*>) "\"host\"" else null
        }
        assertEquals("0.10000000149011612", CypherJson.writeValueAsString(0.1f, encoder = floatText))
        assertEquals("[0.10000000149011612,\"b\"]", CypherJson.writeValueAsString(listOf(0.1f, "b"), encoder = floatText))
        assertEquals("{\"a\":[9.223372036854776E18]}", CypherJson.writeValueAsString(mapOf("a" to listOf(9.223372E18f)), encoder = floatText))
        assertEquals("[{\"a\":0.10000000149011612}]", CypherJson.writeValueAsString(listOf(mapOf("a" to 0.1f)), encoder = floatText))
        assertEquals("[0.10000000149011612]", CypherJson.writeValueAsString(floatArrayOf(0.1f), encoder = floatText))
        assertEquals("[0.10000000149011612,\"b\"]", CypherJson.writeValueAsString(arrayOf<Any?>(0.1f, "b"), encoder = floatText))
        // Beside a temporal value, and in a map whose key is escaped.
        val day = TemporalValue(org.drivine.cypher.sql.Temporal.DATE, "2024-01-01")
        assertEquals("[${CypherJson.writeValueAsString(day)},0.10000000149011612]", CypherJson.writeValueAsString(listOf(day, 0.1f), encoder = floatText))
        assertEquals("{\"$\$k\":0.10000000149011612}", CypherJson.writeValueAsString(mapOf("\$k" to 0.1f), encoder = floatText))
        // A value holding no float is still the encoder's to write.
        assertEquals("\"host\"", CypherJson.writeValueAsString(listOf(0.1, "b"), encoder = floatText))
    }

    @Test
    fun aTreeIsTakenAsItIsAndTheEncoderIsNotAsked() {
        val tree = ObjectNode().put("k", "v")
        assertSame(tree, CypherJson.valueToTree(tree, trees))
        assertEquals("{\"k\":\"v\"}", CypherJson.writeValueAsString(tree, encoder = texts))
        assertEquals(emptyList(), asked)
    }

    @Test
    fun bytesAreTheListOfTheirSignedValuesWhateverTheEncoderWrites() {
        // A host's encoder that writes bytes as base64 text, as Jackson does: the store layout holds them as a graph engine does.
        val base64 = object : CypherEncoder {
            override fun tree(value: Any?): JsonNode? = if (value is ByteArray) TextNode("base64") else null
            override fun text(value: Any?): String? = if (value is ByteArray) "\"base64\"" else null
        }
        val bytes = byteArrayOf(1, 2, -1)
        assertEquals("[1,2,-1]", CypherJson.writeValueAsString(bytes, encoder = base64))
        assertEquals("{\"b\":[1,2,-1],\"n\":1}", CypherJson.writeValueAsString(mapOf("b" to bytes, "n" to 1L), encoder = base64))
        assertEquals("[[1,2,-1]]", CypherJson.writeValueAsString(CypherJson.valueToTree(listOf(bytes), base64)))
        assertEquals("[]", CypherJson.writeValueAsString(byteArrayOf()))
    }

    @Test
    fun withNoEncoderAnApplicationsTypeIsRefused() {
        assertFailsWith<IllegalArgumentException> { CypherJson.valueToTree(Point(1, 2)) }
    }

    @Test
    fun theEncodersTextIsTakenForTheWholeValueAndItsTreeWhereItGivesNone() {
        assertEquals("\"1,2\"", CypherJson.writeValueAsString(Point(1, 2), encoder = texts))
        // The text is asked of the value written alone: inside a container, the tree.
        assertEquals("[{\"x\":1,\"y\":2}]", CypherJson.writeValueAsString(listOf(Point(1, 2)), encoder = texts))
    }

    @Test
    fun decimalsWrittenPlainTakeTheEncodersTreeAndNotItsText() {
        assertEquals("{\"x\":1,\"y\":2}", CypherJson.writeValueAsString(Point(1, 2), plainDecimals = true, encoder = texts))
    }

    @Test
    fun eachStoresCompilerWritesAParameterAsItsEncoderDoes() {
        val p = mapOf("p" to Point(1, 2))
        assertEquals("{\"x\":1,\"y\":2}", PostgresCypherCompiler("g", trees).compile("RETURN \$p", p).parameters["_cy_p"])
        assertEquals("{\"x\":1,\"y\":2}", OracleCypherCompiler("g", true, true, emptySet(), trees).compile("RETURN \$p", p).parameters["_cy_p"])
        assertEquals("\"1,2\"", SqliteCypherCompiler("g", texts).compile("RETURN \$p", p).parameters["_cy_p"])
    }

    /**
     * SQLite's compiler binds a 32-bit float given as the double it widens to, where its encoder writes the float's own
     * text, as Jackson writes `0.1f` as `0.1`: it binds a whole value as the encoder's text, and bound the double 0.1, and
     * the float 2^63 as 9223372000000000000, which found the node keyed by that and not by Long max (#687).
     */
    @Test
    fun sqlitesCompilerBindsAFloatAsItsDoubleWhateverItsEncodersText() {
        val floatText = object : CypherEncoder by trees {
            override fun text(value: Any?): String? = when (value) {
                is Float -> jvmFloatText(value)
                is List<*> -> value.joinToString(",", "[", "]") { if (it is Float) jvmFloatText(it) else CypherJson.writeValueAsString(it) }
                else -> null
            }
        }
        for ((g, bound) in listOf(0.1f to "0.10000000149011612", 9223372036854775808.0f to "9.223372036854776E18", listOf(0.1f) to "[0.10000000149011612]")) {
            assertEquals(bound, SqliteCypherCompiler("g", floatText).compile("RETURN \$p", mapOf("p" to g)).parameters["_cy_p"], "$g")
        }
        // NaN and the infinities as the double's, which SQLite's JSON writes its own way.
        for ((g, double) in listOf(Float.NaN to Double.NaN, Float.NEGATIVE_INFINITY to Double.NEGATIVE_INFINITY, listOf(0.1f, Float.POSITIVE_INFINITY) to listOf(0.1f.toDouble(), Double.POSITIVE_INFINITY))) {
            val bound = SqliteCypherCompiler("g", null).compile("RETURN \$p", mapOf("p" to double)).parameters["_cy_p"]
            assertEquals(bound, SqliteCypherCompiler("g", floatText).compile("RETURN \$p", mapOf("p" to g)).parameters["_cy_p"], "$g")
        }
    }

    @Test
    fun aCompilerMadeWithoutAnEncoderAsksNone() {
        val p = mapOf("p" to Point(1, 2))
        assertFailsWith<IllegalArgumentException> { PostgresCypherCompiler("g").compile("RETURN \$p", p) }
        assertFailsWith<IllegalArgumentException> { OracleCypherCompiler("g").compile("RETURN \$p", p) }
        assertFailsWith<IllegalArgumentException> { SqliteCypherCompiler("g").compile("RETURN \$p", p) }
        // Another compiler's encoder is its own: one made after it, without one, still refuses the value.
        PostgresCypherCompiler("g", trees).compile("RETURN \$p", p)
        assertFailsWith<IllegalArgumentException> { PostgresCypherCompiler("g").compile("RETURN \$p", p) }
    }

    @Test
    fun theOldConstructorsCompileAsTheNewOnesWithNoEncoder() {
        val cypher = "MATCH (n:Person {name: \$name}) RETURN n.age"
        val p = mapOf("name" to "Ada")
        assertEquals(PostgresCypherCompiler("g", null).compile(cypher, p), PostgresCypherCompiler("g").compile(cypher, p))
        assertEquals(SqliteCypherCompiler("g", null).compile(cypher, p), SqliteCypherCompiler("g").compile(cypher, p))
        assertEquals(
            OracleCypherCompiler("g", false, false, setOf("Person" to "name"), null).compile(cypher, p),
            OracleCypherCompiler("g", nullsEqualStored = false, eraStored = false, indexedProperties = setOf("Person" to "name")).compile(cypher, p),
        )
    }

    /** An encoder that writes [target] as the text `"MARK"`, asking nothing of a tree, and keeps what it was asked of. */
    private fun marking(target: Any?) = object : CypherEncoder {
        val textsAsked = mutableListOf<Any?>()
        override fun tree(value: Any?): JsonNode? = null
        override fun text(value: Any?): String? = value.also { textsAsked += it }.takeIf { it == target }?.let { "\"MARK\"" }
    }

    @Test
    fun oraclesLiteralJsonIsWrittenAsTheEncodersText() {
        // A literal the statement writes, a text here, compared as JSON, as an order compares it: an equality compares a text by
        // its key, worked out of it (#287).
        val encoder = marking("x")
        val sql = OracleCypherCompiler("g", true, true, emptySet(), encoder).compile("MATCH (n:N) WHERE n.a > 'x' RETURN n").sql
        assertTrue("x" in encoder.textsAsked, "Not asked of 'x': ${encoder.textsAsked}")
        assertTrue("JSON('\"MARK\"')" in sql, sql)
    }

    @Test
    fun postgresLabelTestIsWrittenAsTheEncodersText() {
        val encoder = marking(listOf("Person"))
        val sql = PostgresCypherCompiler("g", encoder).compile("MATCH (n:Person) RETURN n").sql
        assertTrue(listOf("Person") in encoder.textsAsked, "Not asked of [\"Person\"]: ${encoder.textsAsked}")
        assertTrue("@> '\"MARK\"'" in sql, sql)
    }

    @Test
    fun sqlitesProcedureStepsAreWrittenAsTheEncodersText() {
        val encoder = object : CypherEncoder {
            val textsAsked = mutableListOf<Any?>()
            override fun tree(value: Any?): JsonNode? = null
            override fun text(value: Any?): String? {
                textsAsked += value
                return if (value is Map<*, *> && value.keys == setOf("steps")) "\"MARK\"" else null
            }
        }
        val sql = SqliteCypherCompiler("g", encoder).compile("CREATE (n:N {a: 1})").sql
        assertTrue(encoder.textsAsked.any { it is Map<*, *> && it.keys == setOf("steps") }, "Not asked of the steps: ${encoder.textsAsked}")
        assertTrue("MARK" in sql, sql)
    }

    @Test
    fun theEncodersTextIsTakenWhereItHoldsNoKeyThatBeginsWithADollarAndItsTreeWhereItDoes() {
        // Text the encoder writes, spaced so it is told from the compact text its tree is written as: taken as it is where no map in
        // it has a key that begins with `$`, written `$` or `\u0024`, whatever its texts hold; else its tree, each such key held with
        // one more `$`, as a user's is. A JSON reader, not the scan of the text, tells which here.
        val random = kotlin.random.Random(1013)
        // Texts, each a key or a text value: begun with `$` or `\u0024`, holding one past their start, or holding `"$k":` escaped.
        val strings = listOf("\"k\"", "\"\$k\"", "\"\\u0024k\"", "\"\\u0024\"", "\"k\$\"", "\"\\\\u0024k\"", "\"\\\"\$k\\\":\"", "\"\\\\\"", "\"\$\"", "\"\\u0041\$\"")
        fun space() = listOf("", " ", "\n ").random(random)
        fun json(depth: Int): String = when (if (depth > 3) 0 else random.nextInt(4)) {
            0 -> (strings + listOf("1", "true", "null")).random(random)
            1 -> (0 until random.nextInt(3)).joinToString(",", "[", "]") { space() + json(depth + 1) + space() }
            // Each key once: a key given twice is read as its last, as the text's scan doesn't.
            else -> strings.shuffled(random).take(random.nextInt(3)).joinToString(",", "{", "}") { key -> space() + key + space() + ":" + space() + json(depth + 1) }
        }
        fun dollarKeyed(node: JsonNode, held: Boolean = false): Boolean =
            (node is ObjectNode && node.fieldNames().asSequence().any { it.startsWith('$') && !(held && it.startsWith("$$")) }) || node.any { dollarKeyed(it, held) }
        var checked = 0
        var keyed = 0
        repeat(if (target == "jvm") 20_000 else 2_000) {
            val text = space() + json(0) + space()
            val tree = CypherJson.readTree(text)
            val encoder = object : CypherEncoder {
                override fun tree(value: Any?) = if (value is Point) tree else null
                override fun text(value: Any?) = if (value is Point) text else null
            }
            val written = CypherJson.writeValueAsString(Point(0, 0), encoder = encoder)
            if (dollarKeyed(tree)) {
                keyed++
                assertEquals(CypherJson.writeValueAsString(CypherJson.valueToTree(Point(0, 0), encoder)), written, "on $target: $text")
                assertTrue(!dollarKeyed(CypherJson.readTree(written), held = true), "on $target: $text as $written")
            } else {
                assertEquals(text, written, "on $target: $text")
            }
            checked++
        }
        assertTrue(checked == (if (target == "jvm") 20_000 else 2_000) && keyed > checked / 10 && checked - keyed > checked / 10, "on $target: $checked texts, $keyed keyed")
    }

    @Test
    fun oraclesParameterKeyedAsExtendedJsonHoldsTheEncodersKeyAsAUsersIs() {
        // A host's tree with a key as extended JSON's: the key held with one more `$`, as a user's is (ValueLayout.escape), which
        // extended JSON reads as the key it is, not {"$numberLong": "5"} as the number 5; so its float is extended JSON's double,
        // as in any other parameter, and the key is read back as the host gave it.
        val encoder = CypherEncoder { value ->
            if (value is Point) ObjectNode().put("\$numberLong", value.x.toString()).apply { set<JsonNode>("d", DoubleNode(2.0)) } else null
        }
        val compiled = OracleCypherCompiler("g", true, true, emptySet(), encoder).compile("RETURN \$p", mapOf("p" to Point(5, 0)))
        assertEquals("{\"\$\$numberLong\":\"5\",\"d\":{\"\$numberDouble\":\"2.0\"}}", compiled.parameters["_cy_p"])
        assertEquals("{\"\$numberLong\":\"5\",\"d\":2.0}", CypherJson.writeValueAsString(org.drivine.cypher.store.ValueLayout.read(CypherJson.readTree("{\"\$\$numberLong\":\"5\",\"d\":2.0}"))))
    }
}
