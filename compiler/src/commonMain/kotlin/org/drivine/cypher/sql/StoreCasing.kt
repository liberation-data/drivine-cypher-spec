package org.drivine.cypher.sql

import org.drivine.cypher.text.CommonUnicode
import org.drivine.cypher.text.SearchText

/**
 * A text lowered on Postgres as Java's `toLowerCase(Locale.ROOT)` lowers it, as Neo4j's `toLower()` does: the one source of
 * it on the store (liberation-data/drivine-cypher-spec#919). Compiled `toLower()` writes [lower] where it is read, and the
 * store's `<graph>_lower` function ([org.drivine.cypher.store.ddl.PostgresWriteFunctions.lower]) is [lower] over its
 * argument, which `<graph>_lowered` writes each lowercased copy of a `@CaseInsensitive` property by, and each library's fill
 * of the copies calls. So a lookup's `copy = toLower($p)` compares texts lowered by one expression, and a copy can't drift
 * from what a lookup lowers its value to.
 */
internal object PostgresCasing {

    /**
     * The SQL text [t] lowered as Java lowers it. Postgres's `lower` lowers `İ` to `i`, where Java lowers it to `i` and a
     * combining dot above; leaves the capitals later than its tables ([LATER_CAPITALS]); and lowers each `Σ` to `σ`, where
     * Java lowers one that ends a word to `ς`: one with a cased character before it in its word, and none after. A text that
     * holds one of these is written so first, a `Σ` as `ς` where [SIGMA]'s steps read it as ending its word; any other, as
     * before, by `lower` alone. A text that holds U+E000, which marks a sigma on the way, has its sigmas lowered by `lower`
     * alone, so that the U+E000 it holds is kept.
     *
     * The text replaced is read twice, so it is bound once by [bind]: the compiler's `shared`, and in the store's function a
     * subquery of its own ([bound]). The replacements add no U+E000, so the text replaced holds one where the text does.
     */
    fun lower(t: String, bind: (String, (String) -> String) -> String = ::bound): String {
        val replaced = LOWER_REPLACED.entries.fold(t) { text, (from, to) -> "replace($text, '$from', '$to')" }
        val written = bind(replaced) { r ->
            val marked = "regexp_replace($r, '${sql(SIGMA.marked)}', '${sql(SIGMA.markedWith)}', 'g')"
            val steps = "replace(regexp_replace($marked, '${sql(SIGMA.unmarked)}', '${sql(SIGMA.unmarkedWith)}', 'g'), '${FinalSigma.MARK}', 'ς')"
            "lower(CASE WHEN strpos($r, 'Σ') > 0 AND strpos($r, '${FinalSigma.MARK}') = 0 THEN $steps ELSE $r END)"
        }
        return "CASE WHEN $t ~ '[Σ${LOWER_REPLACED.keys.joinToString("")}]' THEN $written ELSE lower($t) END"
    }

    /** [body] over [value], bound in a subquery of its own and read by name. */
    private fun bound(value: String, body: (String) -> String): String = "(SELECT ${body("lc.r")} FROM (SELECT $value AS r) lc)"

    /**
     * Capitals Unicode 16.0 gives a lower case, which Postgres's tables (17, as the test container runs it) don't: Garay,
     * U+1C89, U+A7CB … Measured on every code point (liberation-data/drivine-cypher-spec#919). The small letters beside them
     * are `PostgresCypherCompiler`'s, which uppers them.
     */
    private val LATER_CAPITALS = listOf(0x1C89, 0xA7CB, 0xA7CC, 0xA7DA, 0xA7DC) + (0x10D50..0x10D65)

    /** What [lower] replaces before `lower`: `İ`, and the capitals later than Postgres's tables, as Java lowers them. */
    private val LOWER_REPLACED: Map<String, String> by lazy {
        (listOf(0x130) + LATER_CAPITALS).associate { cp ->
            val one = CommonUnicode.codePointText(cp)
            one to SearchText.lowercase(one)
        }
    }

    /** The final sigma's two steps, of every character Java's word breaks join letters across (see [lower]). */
    private val SIGMA = FinalSigma(FinalSigma.MID_WORD)
}

/**
 * A text lowered and uppered on Oracle as Java's `toLowerCase(Locale.ROOT)` and `toUpperCase(Locale.ROOT)` do, as Neo4j's
 * `toLower()` and `toUpper()` do: the one source of them on the store (liberation-data/drivine-cypher-spec#919). The store's
 * `<graph>_lower` function (`OracleCypherCompiler.lowerFunction`) is [lower] over its argument, a CLOB, which each library's
 * write block writes a `@CaseInsensitive` property's lowercased copy by, and its fill of the copies calls; `<graph>_lower_short`
 * is [lower] over a `VARCHAR2`, and `<graph>_upper` and `<graph>_upper_short` are [upper] over each
 * (`OracleCypherCompiler.casingFunctions`). Compiled `toLower()` and `toUpper()` call those, or compiled with
 * `GraphOptions.casingStored = false` write [lower] and [upper] where they are read. So a lookup's `copy = toLower($p)`
 * compares texts lowered by one expression.
 */
internal object OracleCasing {

    /**
     * The SQL text [t] lowered as Java lowers it. Oracle's `LOWER` lowers `İ` to `i`, where Java lowers it to `i` and a
     * combining dot above; leaves `Ⱥ` and `Ⱦ`, later than its tables; and lowers each `Σ` to `σ`, where Java lowers one that
     * ends a word to `ς`. A text that holds one of these is written so first, a `Σ` as `ς` where [SIGMA]'s steps read it as
     * ending its word; any other, as before, by `LOWER` alone. A text that holds U+E000, which marks a sigma on the way, has
     * its sigmas lowered by `LOWER` alone, so that the U+E000 it holds is kept.
     *
     * [t] is a CLOB where [clob]; else a `VARCHAR2`, which is cut off past 4,000 bytes where `REPLACE` makes it longer, and a
     * code point replaced or marked takes half as many bytes again at most (`Ⱦ` to `ⱦ`, `Σ` to U+E000), so a longer one is
     * null here, and the compiler lowers it as a CLOB (`OracleCypherCompiler.texts`).
     */
    fun lower(t: String, clob: Boolean): String {
        val replaced = LOWER_REPLACED.entries.fold(t) { text, (from, to) -> "REPLACE($text, '$from', '$to')" }
        val marked = "REGEXP_REPLACE($replaced, '${sql(SIGMA.marked)}', '${sql(SIGMA.markedWith)}')"
        val steps = "REPLACE(REGEXP_REPLACE($marked, '${sql(SIGMA.unmarked)}', '${sql(SIGMA.unmarkedWith)}'), '${FinalSigma.MARK}', 'ς')"
        val written = "LOWER(CASE WHEN INSTR($t, 'Σ') > 0 AND INSTR($t, '${FinalSigma.MARK}') = 0 THEN $steps ELSE $replaced END)"
        val fits = if (clob) written else "CASE WHEN LENGTHB($t) <= ${OracleCypherCompiler.SHORT_TEXT * 2 / 3} THEN $written END"
        return "CASE WHEN REGEXP_LIKE($t, '[Σ${LOWER_REPLACED.keys.joinToString("")}]') THEN $fits ELSE LOWER($t) END"
    }

    /**
     * The SQL text [t] uppered as Java's `toUpperCase(Locale.ROOT)` uppers it, as Neo4j's `toUpper()` does. Oracle's `UPPER`
     * maps each code point to one or none, so where a text holds one Java uppers otherwise it is first replaced by Java's upper
     * case: the 102 Java uppers to several (`ß` to `SS`, a ligature to its letters), and the 20 letters later than Oracle's
     * tables (`ɐ` to `Ɐ` …). And `UPPER` maps U+A7D3 and U+A7D5, which have no upper case, to U+A7D2 and U+A7D4, which
     * Unicode has not assigned: those are put back after it. A text that holds none of these is uppered by `UPPER` alone, as
     * before. Measured on every code point, Oracle 23.26 (liberation-data/drivine-cypher-spec#919).
     *
     * [t] is a CLOB where [clob]; else a `VARCHAR2`, which is cut off past 4,000 bytes where `REPLACE` makes it longer, and a
     * code point replaced takes three times as many bytes at most (`ΐ` to `Ϊ́`), so a longer one is null here, and the
     * compiler uppers it as a CLOB (`OracleCypherCompiler.texts`). The store's `<graph>_upper` and `<graph>_upper_short` are
     * this over their argument, a CLOB and a `VARCHAR2` (`OracleCypherCompiler.casingFunctions`).
     */
    fun upper(t: String, clob: Boolean): String {
        val replaced = UPPER_REPLACED.entries.fold(t) { text, (from, to) -> "REPLACE($text, '$from', '$to')" }
        val fixed = UPPER_PUT_BACK.entries.fold("UPPER($replaced)") { text, (from, to) -> "REPLACE($text, '$from', '$to')" }
        val fits = if (clob) fixed else "CASE WHEN LENGTHB($t) <= ${OracleCypherCompiler.SHORT_TEXT / 3} THEN $fixed END"
        return "CASE WHEN REGEXP_LIKE($t, '[${UPPER_REPLACED.keys.joinToString("") + UPPER_PUT_BACK.values.joinToString("")}]') THEN $fits ELSE UPPER($t) END"
    }

    /**
     * What [upper] replaces before Oracle's `UPPER`: each code point Java uppers to several, and each Java uppers to one that
     * Oracle 23.26's `UPPER` leaves as it is (measured on every code point), with what Java uppers it to.
     */
    private val UPPER_REPLACED: Map<String, String> by lazy {
        val later = listOf(0x19B, 0x23F, 0x240, 0x250, 0x251, 0x252, 0x25C, 0x261, 0x264, 0x265, 0x266, 0x26A, 0x26B, 0x26C, 0x271, 0x27D, 0x282, 0x287, 0x29D, 0x29E)
        CommonUnicode.upperedToSeveral + later.associate { cp ->
            val one = CommonUnicode.codePointText(cp)
            one to SearchText.uppercase(one)
        }
    }

    /** What Oracle 23.26's `UPPER` maps a code point with no upper case to, and the code point it is (see [upper]). */
    private val UPPER_PUT_BACK: Map<String, String> = mapOf("꟒" to "ꟓ", "꟔" to "ꟕ")

    /** What [lower] replaces before Oracle's `LOWER`: `İ` as Java lowers it, and `Ⱥ` and `Ⱦ`, which Oracle 23.26 leaves. */
    private val LOWER_REPLACED: Map<String, String> = mapOf("İ" to "i̇", "Ⱥ" to "ⱥ", "Ⱦ" to "ⱦ")

    /**
     * The final sigma's two steps, of the common characters Java's word breaks join letters across and the common marks: of
     * every one, the first step is past Oracle's 512 bytes of a regular expression (ORA-12733). See [lower].
     */
    private val SIGMA = FinalSigma(FinalSigma.MID_WORD_COMMON, FinalSigma.MARKS_COMMON)
}

/** [text] as the body of a SQL literal: its quotes doubled. */
private fun sql(text: String) = text.replace("'", "''")
