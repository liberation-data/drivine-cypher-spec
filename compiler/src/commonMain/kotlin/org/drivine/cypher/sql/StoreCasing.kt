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
 * A text lowered on Oracle as Java's `toLowerCase(Locale.ROOT)` lowers it, as Neo4j's `toLower()` does: the one source of it
 * on the store (liberation-data/drivine-cypher-spec#919). Compiled `toLower()` writes [lower] where it is read, and the
 * store's `<graph>_lower` function (`OracleCypherCompiler.lowerFunction`) is [lower] over its argument, a CLOB, which each
 * library's write block writes a `@CaseInsensitive` property's lowercased copy by, and its fill of the copies calls. So a
 * lookup's `copy = toLower($p)` compares texts lowered by one expression.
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
