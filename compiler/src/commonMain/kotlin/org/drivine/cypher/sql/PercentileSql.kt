package org.drivine.cypher.sql

/**
 * The SQL of Neo4j's `percentileDisc()` and `percentileCont()` that picks from a group's [n] values, ordered, at the
 * percentile [p], each a store's IEEE double (Postgres's `float8`, Oracle's `BINARY_DOUBLE`), as Neo4j works it out in Java's
 * doubles (`PercentileDiscFunction` and `PercentileContFunction`): see [SqlCypherCompiler.percentileOf]. Of `+`, `-`, `*`,
 * `FLOOR`, `CEIL` and comparisons alone, so each store works it out alike, and SQLite's doubles check it.
 */
internal object PercentileSql {

    /**
     * `percentileDisc()`'s place, counted from 0: the last where `p` is 1 or there is one value, else `p * n` cut to a whole
     * number, less 1 where it was whole already and not 0. That is `ceil(p * n) - 1`, but for `p * n` of 0.
     */
    fun discPlace(p: String, n: String): String {
        val at = "$p * $n"
        return "CASE WHEN $p = 1 OR $n = 1 THEN $n - 1 WHEN $at <> FLOOR($at) OR FLOOR($at) = 0 THEN FLOOR($at) ELSE FLOOR($at) - 1 END"
    }

    /** `percentileCont()`'s place, a double, counted from 0: `p * (n - 1)`. */
    fun contPlace(p: String, n: String): String = "($p * ($n - 1))"

    /** Where `percentileCont()` is the last value, as it is: `p` is 1, or there is one value. */
    fun contLast(p: String, n: String): String = "$p = 1 OR $n = 1"

    /** Where `percentileCont()`'s place [i] is whole, and the value there is given as it is: an integer is still one (#742). */
    fun contWhole(i: String): String = "FLOOR($i) = CEIL($i)"

    /**
     * The values [lo], at `floor(i)`, and [hi], at `ceil(i)`, as doubles, interpolated at the place [i] as Neo4j writes it:
     * `lo * (ceil - i) + hi * (i - floor)`, each step a double's, so the last digit is Neo4j's: `[1, 1, 1, 5, 5]` at 0.6 is
     * 2.5999999999999996, where `lo + (hi - lo) * (i - floor)` in decimals gave 2.6.
     */
    fun interpolated(lo: String, hi: String, i: String): String = "($lo * (CEIL($i) - $i) + $hi * ($i - FLOOR($i)))"
}
