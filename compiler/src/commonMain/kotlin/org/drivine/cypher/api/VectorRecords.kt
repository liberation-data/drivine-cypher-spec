package org.drivine.cypher.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.MAX_DEPTH
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec

/**
 * The statements that read a graph's vector index records, as `store.yaml`'s `vectorRecords` pins them for each SQL store
 * ([VectorSearch.records]): [made], given [madeParameters] in order at its `?`, counts the graph's catalog, and where it is
 * there [records] gives its rows, each a [VectorRecord], unnamed first and then by name, label and properties, byte by byte.
 */
@DrivineInternalApi
data class VectorRecordsRead(val made: String, val madeParameters: List<String>, val records: String)

/**
 * A row of [VectorRecordsRead.records], each column as the store gives it: the record's [name], [label], [properties] (a JSON
 * list, as text) and [details] (a JSON object, as text), and on SQLite the side [table] the read names where every object the
 * index's create makes is there. Any of them may be null, or text that isn't what it should be: [VectorSearch.parseRecords]
 * reads each as `store.yaml`'s `vectorRecords.rules` say.
 */
@DrivineInternalApi
data class VectorRecord(
    val name: String?,
    val label: String?,
    val properties: String?,
    val details: String?,
    val table: String? = null,
)

/**
 * A graph's vector indexes as a compile request takes them ([GraphOptions.vectorIndexes], [GraphOptions.vectorTables]), and
 * the [warnings] of the records left out for a similarity Drivine doesn't know, each once, in the order read, for the library
 * to say at WARN once for each graph, index and similarity in its process.
 */
@DrivineInternalApi
data class VectorRecordsParsed(
    val vectorIndexes: List<VectorIndexSpec>,
    val vectorTables: Map<String, String>,
    val warnings: List<String>,
)

/** [VectorSearch.parseRecords]: `store.yaml`'s `vectorRecords.rules`. */
@OptIn(DrivineInternalApi::class)
internal object VectorRecords {

    /** A record read: the name it holds (its own or its default, null where it has neither), and its index where it is kept. */
    private class Read(val held: String?, val index: VectorIndexSpec?, val aliases: List<String>, val table: String?)

    fun parse(graph: String, rows: List<VectorRecord>): VectorRecordsParsed {
        val warnings = linkedSetOf<String>()
        val read = rows.map { read(graph, it, warnings) }
        val held = read.mapNotNull { it.held }.toSet()
        val given = linkedMapOf<String, Read>()
        // Each own or default name of a record kept first, then each alias no record holds: a record read first wins.
        read.forEach { r -> if (r.index != null && r.held != null && r.held !in given) given[r.held] = r }
        read.forEach { r -> if (r.index != null) r.aliases.forEach { alias -> if (alias !in held && alias !in given) given[alias] = r } }
        return VectorRecordsParsed(
            vectorIndexes = given.map { (name, r) -> if (name == r.held) r.index!! else r.index!!.copy(name = name) },
            vectorTables = given.mapNotNull { (name, r) -> r.table?.let { name to it } }.toMap(),
            warnings = warnings.toList(),
        )
    }

    private fun read(graph: String, row: VectorRecord, warnings: MutableSet<String>): Read {
        val details = json(row.details) as? JsonObject ?: JsonObject(emptyMap())
        val property = (json(row.properties) as? JsonArray)?.singleOrNull()?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content
        val name = row.name?.takeUnless(::blank)
        val held = name ?: if (row.label != null && property != null) "${row.label}_${property}_vector" else null
        val aliases = (details["aliases"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeUnless(::blank) }
        val dimensions = dimensions(details["dimensions"])
        if (row.label == null || property == null || dimensions == null) return Read(held, null, aliases, row.table)
        val similarity = when (val given = details["similarity"]) {
            null, JsonNull -> SimilarityFunction.COSINE
            else -> SimilarityFunction.entries.firstOrNull { given is JsonPrimitive && given.isString && given.content == it.name }
                ?: run {
                    val shown = if (given is JsonPrimitive && given.isString) given.content else given.toString()
                    warnings += "The vector index $held of graph '$graph' measures by '$shown', which isn't a similarity Drivine knows, so it isn't searched."
                    return Read(held, null, aliases, row.table)
                }
        }
        return Read(held, VectorIndexSpec(row.label, property, dimensions, similarity, name = name), aliases, row.table)
    }

    /**
     * [text] read as JSON, null where it is none or isn't JSON: kotlinx.serialization reads it, as the compiler reads a
     * request's text the JSON parser doesn't ([org.drivine.cypher.json.CypherJson.readTree]), keeping each number's text as
     * written; a word it takes unquoted that is no JSON value (`not`, `1.5f`) makes the text no JSON. Text that nests past
     * [MAX_DEPTH] is none too, as no writer writes such a record, and reading it would recurse as deep; and so is a string
     * that holds a control character unescaped, which JSON doesn't allow and kotlinx.serialization reads.
     */
    private fun json(text: String?): JsonElement? {
        if (text == null || !held(text)) return null
        return try {
            Json.parseToJsonElement(text).takeIf(::plain)
        } catch (e: Exception) {
            null
        }
    }

    /** Whether each value [element] holds unquoted is JSON's: `true`, `false`, `null` or a number as JSON writes one. */
    private fun plain(element: JsonElement): Boolean = when (element) {
        is JsonNull -> true
        is JsonObject -> element.values.all(::plain)
        is JsonArray -> element.all(::plain)
        is JsonPrimitive -> element.isString || element.content == "true" || element.content == "false" || JSON_NUMBER.matches(element.content)
    }

    /** Whether [text]'s arrays and objects nest, outside its strings, at most [MAX_DEPTH] deep, and its strings hold no control character unescaped. */
    private fun held(text: String): Boolean {
        var depth = 0
        var inString = false
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            when {
                inString -> if (c < ' ') return false else if (c == '\\') i++ else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '[' || c == '{' -> if (++depth > MAX_DEPTH) return false
                c == ']' || c == '}' -> depth--
            }
        }
        return true
    }

    /**
     * The size [given] says, read exactly from its text: a whole number from 1 to [Int.MAX_VALUE], written as a JSON number
     * or as text of one, trimmed, in ASCII digits (`"+3"`, `".5e1"`, `"3."`); null for any other value, a fraction however
     * small, and a number past the range, however written.
     */
    private fun dimensions(given: JsonElement?): Int? {
        if (given !is JsonPrimitive || given is JsonNull) return null
        val text = if (given.isString) given.content.trim { it.isWhitespace() } else given.content.takeIf { JSON_NUMBER.matches(it) } ?: return null
        val match = DECIMAL.matchEntire(text) ?: return null
        val (sign, whole, fraction, exponent) = match.destructured
        if (whole.isEmpty() && fraction.isEmpty()) return null
        // Its value is digits × 10^scale, read without rounding: a sign, a fraction or a size past the range leave it out.
        var digits = (whole + fraction).trimStart('0')
        if (digits.isEmpty() || sign == "-") return null
        // An exponent past a long's range is as far past the size's as one of a trillion: held so, the sums below can't overflow.
        val e = (exponent.toLongOrNull() ?: if (exponent.isEmpty()) 0L else if (exponent.startsWith("-")) -EXPONENT_HELD else EXPONENT_HELD)
            .coerceIn(-EXPONENT_HELD, EXPONENT_HELD)
        var scale = e - fraction.length
        val zeros = digits.length - digits.trimEnd('0').length
        digits = digits.dropLast(zeros)
        scale += zeros
        if (scale < 0 || digits.length + scale > 10) return null
        return (digits + "0".repeat(scale.toInt())).toLong().takeIf { it <= Int.MAX_VALUE }?.toInt()
    }

    /** The furthest an exponent is read, either way: far past any size's, and far short of a long's overflow. */
    private const val EXPONENT_HELD = 1_000_000_000_000L

    /**
     * Whether [text] is empty or only whitespace, as Kotlin's `Char.isWhitespace` says on every target (`store.yaml`'s
     * rules pin its 28 code points: not U+0085, U+180E or U+FEFF), as [VectorIndexSpec] refuses a name.
     */
    private fun blank(text: String): Boolean = text.all { it.isWhitespace() }

    /** A number as JSON writes one. */
    private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)([.][0-9]+)?([eE][+-]?[0-9]+)?")

    /** A number as a record's text may write its size: a sign, ASCII digits with a point among or after them, an exponent. */
    private val DECIMAL = Regex("([+-]?)([0-9]*)(?:[.]([0-9]*))?(?:[eE]([+-]?[0-9]+))?")
}
