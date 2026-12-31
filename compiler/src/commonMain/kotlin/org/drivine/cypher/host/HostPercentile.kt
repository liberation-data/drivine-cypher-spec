package org.drivine.cypher.host

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.ArrayNode
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.JsonNodeFactory
import org.drivine.cypher.sql.FailCode
import org.drivine.cypher.sql.Failure
import org.drivine.cypher.store.SqliteCypherValues
import kotlin.math.ceil

/**
 * Neo4j's `percentileDisc()` and `percentileCont()` of a group's values, as its `PercentileDiscFunction` and
 * `PercentileContFunction` work them out, for SQLite's host function ([HostFunctions.percentile]); Postgres's and Oracle's SQL
 * work them out alike ([org.drivine.cypher.sql.PercentileSql]).
 *
 * The values that are not null are ordered by their doubles as Java's `Double.compare` orders them, -0.0 before 0.0 and NaN
 * last, those equal (`2` and `2.0`) in the order they came. `percentileDisc` is the last where the percentile is 1 or there is
 * one value, else the value at `p * n` cut to a whole number, less 1 where it was whole already and not 0; `percentileCont` the
 * last likewise, else the value at `i = p * (n - 1)` where that is whole, and else `lo * (ceil(i) - i) + hi * (i - floor(i))`
 * of the two either side, in doubles. A value picked is given as it is, an integer still one.
 */
@DrivineInternalApi
object HostPercentile {

    /**
     * Why the statement fails, as Neo4j fails it as it runs: a value that is no number (22N38>22N01), or a percentile null, NaN or
     * out of [0, 1] (22003>22N03). [failure] holds Neo4j's code beside the message, which the host function fails the statement
     * with ([Failure.text]); the message is the words alone.
     */
    class Refused(val failure: Failure) : RuntimeException(failure.message)

    /**
     * `percentileCont()` or `percentileDisc()`, by its [name], of the items of [list] at [percentile]: null where no item is a
     * value. The percentile is read where there is a value, as Neo4j reads it at the first: null, NaN or out of [0, 1] fails.
     */
    fun of(list: ArrayNode?, percentile: JsonNode?, name: String): JsonNode? {
        val values = list?.filter { !it.isNull } ?: emptyList()
        if (values.isEmpty()) return null
        values.firstOrNull { !it.isNumber && !SqliteCypherValues.isNaN(it) }?.let {
            throw Refused(FailCode.ARGUMENT_TYPE("$name() takes integers and floats alone, as in Neo4j: ${SqliteCypherValues.write(it)}"))
        }
        val p = when {
            percentile == null -> throw Refused(FailCode.NUMBER_RANGE("$name() takes a percentile from 0.0 to 1.0, not null, as in Neo4j: "))
            // NaN fails, as Neo4j 2026.11.0 fails it, where 2026.10.1 cast its places to int, NaN to 0, and picked the first (#899).
            SqliteCypherValues.isNaN(percentile) -> throw Refused(FailCode.NUMBER_RANGE("$name() takes a percentile from 0.0 to 1.0, not NaN, as in Neo4j: "))
            percentile.isNumber -> percentile.doubleValue()
            else -> throw Refused(FailCode.NUMBER_RANGE("$name() takes a percentile from 0.0 to 1.0, as in Neo4j: ${SqliteCypherValues.write(percentile)}"))
        }
        if (p < 0.0 || p > 1.0) throw Refused(FailCode.NUMBER_RANGE("$name() takes a percentile from 0.0 to 1.0, as in Neo4j: ${SqliteCypherValues.write(percentile)}"))
        // sortedWith is stable: values equal as doubles keep the order they came in.
        val sorted = values.sortedWith { a, b -> double(a).compareTo(double(b)) }
        val n = sorted.size
        return if (name.equals("percentileDisc", ignoreCase = true)) sorted[discPlace(p, n)] else cont(sorted, p, n)
    }

    /** `percentileDisc()`'s place among [n] values at [p], counted from 0. */
    fun discPlace(p: Double, n: Int): Int {
        if (p == 1.0 || n == 1) return n - 1
        val at = p * n
        val whole = at.toInt()
        return if (at != whole.toDouble() || whole == 0) whole else whole - 1
    }

    private fun cont(sorted: List<JsonNode>, p: Double, n: Int): JsonNode {
        if (p == 1.0 || n == 1) return sorted[n - 1]
        val i = p * (n - 1)
        val floor = i.toInt()
        val ceil = ceil(i).toInt()
        if (floor == ceil || floor == n - 1) return sorted[floor]
        return JsonNodeFactory.instance.numberNode(double(sorted[floor]) * (ceil - i) + double(sorted[ceil]) * (i - floor))
    }

    /** A number as a double, as Java's `doubleValue()` reads it: NaN for SQLite's NaN, a whole number the double nearest it. */
    private fun double(node: JsonNode) = if (SqliteCypherValues.isNaN(node)) Double.NaN else node.doubleValue()
}
