package org.drivine.cypher.sql

/**
 * The SQL of Neo4j's `percentileDisc()` and `percentileCont()` that picks from a group's [n] values, ordered, at the
 * percentile [p], each a store's IEEE double (Postgres's `float8`, Oracle's `BINARY_DOUBLE`), as Neo4j works it out in Java's
 * doubles (`PercentileDiscFunction` and `PercentileContFunction`): see [SqlCypherCompiler.percentileOf]. Of `+`, `-`, `*`,
 * `FLOOR`, `CEIL`, `abs` and comparisons alone, so each store works it out alike, and SQLite's doubles check it.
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

    /**
     * [interpolated], each product as IEEE's `*` gives it ([product]), for a store whose `*` fails a product that rounds to 0
     * (Postgres's `float8`, 'value out of range: underflow'), where Java's is 0: `[5e-324, 1e-323]` at 0.5 is 4.9E-324, as in
     * Neo4j, and `[0.0, 5e-324]` at 0.5 is 0.0. The sum is the store's own `+`, which fails only past a double's range.
     */
    fun interpolatedExactly(lo: String, hi: String, i: String): String {
        val v = "pct_v"
        return "(SELECT ${product("$v.lo", "$v.a")} + ${product("$v.hi", "$v.b")} " +
            "FROM (SELECT $lo AS lo, $hi AS hi, CEIL($i) - $i AS a, $i - FLOOR($i) AS b) $v)"
    }

    /** [x] times [y], a double from 0 to 1, as IEEE's `*` gives it: 0 where [underflows], else the store's own `*`, which then gives no 0. */
    fun product(x: String, y: String): String = "CASE WHEN ${underflows(x, y)} = 1 THEN 0 ELSE $x * $y END"

    /**
     * 1 where [x] times [y], a double from 0 to 1, rounds to 0 from two numbers not 0, as IEEE rounds it, that is where
     * `|x| * y` is 2^-1075 or less, exactly; else 0. Worked out by no step that rounds to 0 or past a double's range, so no
     * store fails it: only where both are 0.5 or less and one is 2^-300 or less may the product be so small, and there each
     * such is scaled by 2^700, exactly, and the product of the two, `p`, compared with 2^-1075 scaled alike, `t`. Where `p` is
     * `t`, the product rounded to it, and Dekker's exact error of `p`, of the two split by Veltkamp's 2^27 + 1, tells which
     * side of `t` it was: `5e-324 * 0.5` is 2^-1075 exactly, which rounds to 0, to the even, as in Java.
     */
    fun underflows(x: String, y: String): String {
        val (s, d) = "pct_s" to "pct_d"
        fun scaled(v: String) = "CASE WHEN $v <= $SMALL THEN $v * $SCALE ELSE $v END"
        fun high(v: String) = "($SPLIT * $v - ($SPLIT * $v - $v))"
        val error = "((($d.xh * $d.yh - $d.p) + $d.xh * ($d.y - $d.yh) + ($d.x - $d.xh) * $d.yh) + ($d.x - $d.xh) * ($d.y - $d.yh))"
        val scaledBoth = "abs($x) <= $SMALL AND $y <= $SMALL"
        val exact = "(SELECT CASE WHEN $d.p < $d.t OR ($d.p = $d.t AND $error <= 0) THEN 1 ELSE 0 END " +
            "FROM (SELECT $s.x AS x, $s.y AS y, $s.t AS t, $s.x * $s.y AS p, ${high("$s.x")} AS xh, ${high("$s.y")} AS yh " +
            "FROM (SELECT ${scaled("abs($x)")} AS x, ${scaled(y)} AS y, CASE WHEN $scaledBoth THEN $BOTH_SCALED ELSE $ONE_SCALED END AS t) $s) $d)"
        // A CASE, as AND and OR may be worked out in any order: the products are worked out only where none is past a double's range.
        return "CASE WHEN $x = 0 OR $y = 0 OR abs($x) > 0.5 OR $y > 0.5 OR (abs($x) > $SMALL AND $y > $SMALL) THEN 0 ELSE $exact END"
    }

    /** 2^-300, 2^700, 2^-1075 scaled by 2^700 and by 2^1400, by the decimals that read as them exactly, and Veltkamp's 2^27 + 1. */
    const val SMALL = "4.909093465297727E-91"
    const val SCALE = "5.260135901548374E210"
    const val ONE_SCALED = "1.2994262207056124E-113"
    const val BOTH_SCALED = "6.835158514946912E97"
    const val SPLIT = "134217729"
}
