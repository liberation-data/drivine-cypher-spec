package org.drivine.cypher.text

import org.drivine.cypher.oracle.StandIns
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [CommonUnicode], what every target reads a full-text query, `toLower()` and `toUpper()` by, from Neo4j's JVM's tables, against the JVM the
 * tests run on: every code point's classes, lower case and upper case, every code point beside a capital sigma in each place its word may
 * hold it, and random texts of the characters a final sigma turns on. That JVM may be of an earlier Unicode release than
 * Neo4j's: what it can't judge, a code point Unicode 15.1 or 16.0 assigned or changed or that the tables map to one
 * ([StandIns.judged]), is left to [theTablesAreOfNeo4jsUnicodeRelease] and to `gen/unicode-data.sh --check`
 * (liberation-data/drivine-cypher-spec#939). The stand-in fuzz checks each target against Java's answers over fewer texts.
 */
class CommonUnicodeTest {

    private fun show(s: String) = s.codePoints().toArray().joinToString(" ") { it.toString(16) }

    /** [c] beside a capital sigma in each place its word may hold it, and with a cased mark (U+0345) that only a word or a number takes in after it. */
    private fun sigmaContexts(c: String) =
        listOf("${c}Σ", "1${c}Σ", "Α${c}Σ", "ΑΣ${c}", "ΑΣ${c}Β", "Σ${c}", "a-${c}Σ", "Α${c}-Σ", "1,${c}Σ", "${c}ͅΣ", "ΑΣ${c}ͅ", "\$${c}ͅΣ")

    /** Whether this JVM can judge [text]: see [StandIns.ofThisJdk]. */
    private fun judged(text: String) = StandIns.ofThisJdk(text)

    @Test
    fun theTablesAreOfNeo4jsUnicodeRelease() {
        // Measured on Neo4j 2026.10.1 (JDK 25.0.5, Unicode 16.0): letters Unicode 16.0 gives a case, which 15.0 left without.
        val lowered = (0x10D50..0x10D65).associateWith { it + 0x20 } +
            mapOf(0x1C89 to 0x1C8A, 0xA7CB to 0x0264, 0xA7DC to 0x019B, 0xA7CC to 0xA7CD, 0xA7DA to 0xA7DB)
        for ((capital, small) in lowered) {
            assertEquals(String(Character.toChars(small)), CommonUnicode.lowercase(String(Character.toChars(capital))), "U+${capital.toString(16)}")
        }
        // And their upper case, the other way, as Neo4j's toUpper() gives it.
        for ((capital, small) in lowered) {
            assertEquals(String(Character.toChars(capital)), CommonUnicode.uppercase(String(Character.toChars(small))), "U+${small.toString(16)}")
        }
        // Garay letters are a word's, as Neo4j's JVM reads them, and so are the combining Latin small letters, which 16.0 makes
        // Alphabetic.
        assertTrue(CommonUnicode.isWordChar(0x10D50) && CommonUnicode.isWordChar(0x10D70))
        assertTrue((0x363..0x36F).all(CommonUnicode::isWordChar) && (0x1DD3..0x1DE6).all(CommonUnicode::isWordChar))
        // After U+1171E, which 16.0's word breaks read otherwise, a capital sigma is final, as Neo4j's JVM lowers it.
        assertEquals("\uD805\uDF1E\u0345ς", CommonUnicode.lowercase("\uD805\uDF1E\u0345Σ"))
        // What an earlier JDK leaves unjudged is what it hasn't assigned and what 16.0 reads otherwise, and no more.
        if (Runtime.version().feature() < 25) {
            assertEquals(5_812, StandIns.UNICODE_16_ASSIGNED.sumOf { it.count() })
            assertTrue(StandIns.UNICODE_16_ASSIGNED.none { range -> range.any(Character::isDefined) })
            assertEquals(90, StandIns.UNICODE_16_CHANGED.size)
            // And each code point it excuses as one 16.0 reads otherwise is read otherwise here: as a word's, or by a capital
            // sigma beside it. An excuse a code point doesn't need would hide a wrong answer of the tables.
            val unlike = StandIns.UNICODE_16_CHANGED.filter { cp ->
                val word = Character.isAlphabetic(cp) || Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt()
                CommonUnicode.isWordChar(cp) != word ||
                    sigmaContexts(String(Character.toChars(cp))).any { CommonUnicode.lowercase(it) != it.lowercase() }
            }
            assertEquals(StandIns.UNICODE_16_CHANGED.sorted(), unlike.sorted())
        }
    }

    @Test
    fun everyCodePointIsClassedLoweredAndUpperedAsJavaClassesLowersAndUppersIt() {
        val wrong = mutableListOf<String>()
        val oracle = setOf(Character.LETTER_NUMBER, Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK)
        for (cp in 0..0x10FFFF) {
            if (!StandIns.judged(cp) || cp !in 0xD800..0xDFFF && !judged(String(Character.toChars(cp)))) continue
            val word = Character.isAlphabetic(cp) || Character.getType(cp) == Character.DECIMAL_DIGIT_NUMBER.toInt() || cp == '_'.code
            if (CommonUnicode.isWordChar(cp) != word) wrong += "word U+${cp.toString(16)}"
            val alnum = Character.isLetter(cp) || Character.isDigit(cp) || Character.getType(cp).toByte() in oracle
            if (CommonUnicode.isOracleAlnum(cp) != alnum) wrong += "alnum U+${cp.toString(16)}"
            val text = if (cp in 0xD800..0xDFFF) cp.toChar().toString() else String(Character.toChars(cp))
            if (CommonUnicode.lowercase(text) != text.lowercase()) wrong += "lower U+${cp.toString(16)}"
            if (CommonUnicode.uppercase(text) != text.uppercase()) wrong += "upper U+${cp.toString(16)}"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} unlike Java's, such as ${wrong.take(20)}")
    }

    @Test
    fun aCapitalSigmaBesideEachCodePointIsFinalWhereJavaReadsItFinal() {
        val wrong = mutableListOf<String>()
        for (cp in 0..0x10FFFF) {
            val c = if (cp in 0xD800..0xDFFF) cp.toChar().toString() else String(Character.toChars(cp))
            for (text in sigmaContexts(c)) {
                if (judged(text) && CommonUnicode.lowercase(text) != text.lowercase()) wrong += "${show(text)}: Java ${show(text.lowercase())}, ours ${show(CommonUnicode.lowercase(text))}"
            }
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} unlike Java's, such as:\n${wrong.take(20).joinToString("\n")}")
    }

    @Test
    fun textsAreUpperedAsJavaUppersThem() {
        val random = Random(919)
        val wrong = mutableListOf<String>()
        repeat(1_000_000) {
            val text = StandIns.searchText(random)
            if (judged(text) && CommonUnicode.uppercase(text) != text.uppercase()) wrong += "${show(text)}: Java ${show(text.uppercase())}, ours ${show(CommonUnicode.uppercase(text))}"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} unlike Java's, such as:\n${wrong.take(20).joinToString("\n")}")
    }

    @Test
    fun textsOfWhatAFinalSigmaTurnsOnAreLoweredAsJavaLowersThem() {
        val random = Random(665)
        val wrong = mutableListOf<String>()
        repeat(1_000_000) {
            val text = StandIns.searchText(random)
            if (judged(text) && CommonUnicode.lowercase(text) != text.lowercase()) wrong += "${show(text)}: Java ${show(text.lowercase())}, ours ${show(CommonUnicode.lowercase(text))}"
        }
        assertTrue(wrong.isEmpty(), "${wrong.size} unlike Java's, such as:\n${wrong.take(20).joinToString("\n")}")
    }
}
