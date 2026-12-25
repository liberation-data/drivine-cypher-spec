package org.drivine.cypher.host

import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import kotlin.math.sqrt

/**
 * An embedding packed for SQLite's vector side table, and its score against a vector, as each host gives them alike
 * (liberation-data/drivine-cypher-spec#834).
 *
 * A packed embedding is a BLOB: one byte that names its form, [FLOAT32], then each value as a 32-bit float, little-endian.
 * The byte leaves room for another form, an 8-bit one, without another layout.
 */
internal object HostVector {

    /** The form of a packed embedding whose values are 32-bit floats, little-endian. */
    const val FLOAT32: Byte = 1

    /**
     * `drivine_vector_pack(embedding, dimensions)`: [embedding], a JSON array of numbers, packed, each number rounded to the
     * nearest 32-bit float, as a vector index holds it; null where it isn't an array of [dimensions] numbers, so the node
     * is no candidate, as a node whose property isn't is none on every store.
     */
    fun pack(args: HostArgs, result: HostResult) {
        if (args.isNull(0) || args.isNull(1)) return result.nullValue()
        val values = numbers(args.text(0)!!) ?: return result.nullValue()
        if (values.size.toLong() != args.long(1)) return result.nullValue()
        result.blob(packed(values))
    }

    /** [values] packed: [FLOAT32], then each as a 32-bit float, little-endian. */
    fun packed(values: DoubleArray): ByteArray {
        val out = ByteArray(1 + 4 * values.size)
        out[0] = FLOAT32
        values.forEachIndexed { i, value ->
            val bits = value.toFloat().toRawBits()
            for (b in 0 until 4) out[1 + 4 * i + b] = (bits ushr (8 * b)).toByte()
        }
        return out
    }

    /**
     * `drivine_similarity(embedding, vector, similarity)`: the score of [embedding] against [vector], each a packed embedding
     * or a JSON array of numbers, by `COSINE` or `EUCLIDEAN`, in `[0, 1]`, higher the nearer: `(1 + cos) / 2`, and
     * `1 / (1 + d²)`, as the graph engines, Postgres and Oracle score them. Null where either is neither, where they differ
     * in size, or where a cosine is asked of one with no length, which has no direction. Worked out alike on every host:
     * each value as a double, summed in their order, a square root of each length (#834).
     */
    fun similarity(args: HostArgs, result: HostResult) {
        val embedding = vector(args, 0) ?: return result.nullValue()
        val vector = vector(args, 1) ?: return result.nullValue()
        val similarity = args.text(2) ?: return result.nullValue()
        if (embedding.size != vector.size) return result.nullValue()
        val score = when (similarity) {
            "COSINE" -> cosine(embedding, vector)?.let { (1 + it) / 2 }
            "EUCLIDEAN" -> 1 / (1 + squaredDistance(embedding, vector))
            else -> return result.error("drivine_similarity takes COSINE or EUCLIDEAN, not $similarity.")
        }
        if (score == null) result.nullValue() else result.double(score)
    }

    /**
     * The argument [i] as values: a packed embedding's, or a JSON array of numbers'; null where it is neither. An empty BLOB
     * is none, which xerial hands over as null and the native extension as no bytes.
     */
    private fun vector(args: HostArgs, i: Int): DoubleArray? = when (args.type(i)) {
        SqlType.BLOB -> unpacked(args.blob(i) ?: ByteArray(0))
        SqlType.TEXT -> numbers(args.text(i)!!)
        else -> null
    }

    /** A packed embedding's values, each a 32-bit float as a double; null where it isn't one. */
    fun unpacked(bytes: ByteArray): DoubleArray? {
        if (bytes.isEmpty() || bytes[0] != FLOAT32 || (bytes.size - 1) % 4 != 0) return null
        return DoubleArray((bytes.size - 1) / 4) { i ->
            var bits = 0
            for (b in 0 until 4) bits = bits or ((bytes[1 + 4 * i + b].toInt() and 0xff) shl (8 * b))
            Float.fromBits(bits).toDouble()
        }
    }

    /** [text]'s numbers, where it is a JSON array of numbers alone. */
    private fun numbers(text: String): DoubleArray? {
        val node: JsonNode = runCatching { CypherJson.readTree(text) }.getOrNull() ?: return null
        if (!node.isArray || node.any { !it.isNumber }) return null
        return DoubleArray(node.size()) { node[it]!!.doubleValue() }
    }

    private fun cosine(a: DoubleArray, b: DoubleArray): Double? {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA == 0.0 || normB == 0.0) return null
        return dot / (sqrt(normA) * sqrt(normB))
    }

    private fun squaredDistance(a: DoubleArray, b: DoubleArray): Double {
        var sum = 0.0
        for (i in a.indices) {
            val d = a[i] - b[i]
            sum += d * d
        }
        return sum
    }
}
