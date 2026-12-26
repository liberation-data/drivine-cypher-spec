package org.drivine.cypher.sql

/**
 * A capital sigma lowered as Java's `String.toLowerCase(Locale.ROOT)` lowers it, as Neo4j's `toLower()` does, in a SQL store's
 * regular expressions: `ς` where it ends a word, `σ` elsewhere. Java reads it final where a cased character is before it in its
 * word and none after, and reads a word by its legacy `BreakIterator`: letters joined across one character that may stand
 * between them ([midWord], `'`, `.`, `-` …), digits across one that may stand between digits, letters and digits in turn, the
 * marks after a character with it (`org.drivine.cypher.text.CommonUnicode`). A regular expression of either store reads those
 * runs so. It has no lookaround in Oracle's, so it is written in two steps, which [lowered] chains: the last `Σ` of a run that
 * has a cased character before it is marked by U+E000 ([marked]); then a mark with a cased character after it in its run is
 * `σ` ([unmarked]), and any other `ς`. Groups are numbered, as Oracle's regular expressions have no other, and a replacement
 * reads `\1` to `\9` alone.
 *
 * It reads a store's own classes of letters, digits and cased characters (`[:alpha:]`, `[:digit:]`, `[:upper:]`,
 * `[:lower:]`), so where Java's tables count a character otherwise it may differ: a symbol or modifier Java counts as cased but
 * no letter (`Ⓐ`, `ᴬ`, U+0345), a mark a store reads as a letter (U+0363) after a character that stands between letters, a
 * titlecase letter, and kana and ideographs, which Java's word breaks read as words of their own. Measured against Java's own
 * rule: 0 of 100,000 texts of Greek and Latin words, digits and punctuation lowered otherwise
 * (liberation-data/drivine-cypher-spec#919).
 */
internal class FinalSigma(midWord: String, marks: String = MARKS) {
    private val cased = "[[:upper:][:lower:]]"
    private val letter = "[[:alpha:]]"
    private val digit = "[[:digit:]]"
    private val joined = "[‌‍$marks]"
    private val between = "[$midWord]"
    private val betweenDigits = "[\"',.٫]"

    /** A letter and the marks and joiners after it, which go with it. */
    private val withMarks = "$letter$joined*"

    /** A digit and the marks and joiners after it. */
    private val digitWithMarks = "$digit$joined*"

    /**
     * A run's token: letters joined across [between], or digits across [betweenDigits], each with its marks and joiners. 3
     * groups. A mark or joiner goes with the character before it alone, so a run is read as tokens one way: read two ways, as
     * a token of its own too, a run of letters and marks with no sigma to end it was read in as many ways as it has marks,
     * on a store whose engine backtracks (Oracle took minutes on a text of 1,500 `İ`, lowered to `i` and a mark).
     */
    private val token = "($withMarks($between$withMarks)*|$digitWithMarks($betweenDigits$digitWithMarks)*)"

    /**
     * The last `Σ` of each run with a cased character before it, its run before it in `\1`. One pattern, so that each store's
     * engine, which may prefer an alternative's first match to the longest, takes the run to its last `Σ`: a [between] before
     * the sigma only after a letter, at the run's start or as the end of a run of joined letters.
     */
    val marked = "($cased$joined*($between$withMarks)*($between|$token*($withMarks($between$withMarks)*$between)?))Σ"

    /** What [marked] is replaced with: the run before the sigma, and the mark. */
    val markedWith = "\\1$MARK"

    /** A mark with a cased character after it in its run, the run to it in `\1`: the sigma's own marks first. */
    val unmarked = "$MARK($joined*($between$withMarks)*$between?$cased|$joined*($between$withMarks)*$token*($withMarks($between$withMarks)*$between)?$cased)"

    /** What [unmarked] is replaced with: `σ`, and the run after it. */
    val unmarkedWith = "σ\\1"

    companion object {
        /** What marks a final sigma between the two steps: a private use character. */
        const val MARK = ""

        /**
         * The combining marks that go with the character before them: of their blocks, those Unicode counts as no letter, as a
         * store's `[:alpha:]` may read one it counts as a letter (U+0345, U+0363 to U+036F, the combining letters of U+1AB0 to
         * U+1AFF and U+1DC0 to U+1DFF) as a letter, and so a run would be read two ways.
         */
        const val MARKS = "\u0300-\u0344\u0346-\u0362҃-҉᪰-᪾᫁-᫋᫏-᫿᷀-᷒᷵-᷿⃐-⃿︠-︯"

        /**
         * Each character Java's word breaks join two letters across, as a bracket expression's body: the hyphen last, so it
         * is read as itself.
         */
        val MID_WORD = "\"'._­֊־᐀᠆‐-―‧‿⁀⁔⸗⸚⸺⸻⹀⹝" +
            "〜〰゠︱-︴﹍-﹏﹘﹣－＿𐵮𐺭-"

        /** The combining diacritical marks, which Greek and Latin letters take: of [MARKS], the first block's. */
        const val MARKS_COMMON = "\u0300-\u0344\u0346-\u0362"

        /** The common of [MID_WORD]: the ASCII ones, the soft hyphen, the hyphens and the hyphenation point. */
        const val MID_WORD_COMMON = "\"'._­‐-―‧-"
    }
}
