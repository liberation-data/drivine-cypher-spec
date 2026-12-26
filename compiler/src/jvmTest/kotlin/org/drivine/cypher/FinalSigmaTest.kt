package org.drivine.cypher

import org.drivine.cypher.sql.FinalSigma
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.text.CommonUnicode
import java.util.regex.Pattern
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [FinalSigma]'s two steps, read by Java's regular expressions, its classes of the stores' `[:upper:]`, `[:lower:]`, `[:alpha:]`
 * and `[:digit:]` read as Unicode's, lower a capital sigma as Java's `toLowerCase(Locale.ROOT)` does ([CommonUnicode]), on texts
 * of Greek and Latin words, digits and punctuation, with each set of the characters it joins letters across: Postgres's, every
 * one, and Oracle's, the common. Postgres and Oracle run the same steps on the spec's case ("Upper and lower case as Neo4j
 * writes them"), and each library's runner holds them to Neo4j's rows (liberation-data/drivine-cypher-spec#919).
 */
class FinalSigmaTest {

    /** Oracle's steps, of the common characters joining letters and the common marks. */
    private val ORACLE = FinalSigma(FinalSigma.MID_WORD_COMMON, FinalSigma.MARKS_COMMON)

    /** [text] lowered as a store lowers it by [sigma]'s steps, in Java's regular expressions. */
    private fun lowered(sigma: FinalSigma, text: String): String {
        fun java(pattern: String) = Pattern.compile(
            pattern.replace("[:upper:]", "\\p{Upper}").replace("[:lower:]", "\\p{Lower}").replace("[:alpha:]", "\\p{Alpha}").replace("[:digit:]", "\\p{Digit}"),
            Pattern.UNICODE_CHARACTER_CLASS,
        )
        fun replacement(with: String) = with.replace(Regex("""\\(\d)"""), "\\$$1")
        val marked = java(sigma.marked).matcher(text).replaceAll(replacement(sigma.markedWith))
        val unmarked = java(sigma.unmarked).matcher(marked).replaceAll(replacement(sigma.unmarkedWith))
        return unmarked.replace(FinalSigma.MARK, "ς").lowercase()
    }

    private val words = listOf(
        "ΟΔΟΣ", "ΑΣ", "ΣΑΣ", "ΚΟΣΜΟΣ", "Σ", "ΟΔΥΣΣΕΥΣ", "ΑΘΗΝΑΣ", "ΌΣΟΣ", "ΤΗΣ", "Ελλάς", "Ἀθῆναι", "ΣΟΦΙΑ", "ΠΑΣ", "ΑΣΣ", "ΣΣ",
        "Straße", "Hello", "world", "2024", "ΑΣ1", "1Σ", "A.Σ", "ΑΣ'Β", "Ὀδυσσεύς", "ΜΆΘΗΣΗ", "AΣ\u0301", "ΑΣ\u2010Β", "\u05D0\u05D1",
    )
    private val separators = listOf(" ", ", ", ". ", "-", "!", " (", ") ", "\n", "", "'", ".", "_", "__")

    @Test
    fun `a capital sigma in Greek and Latin text lowers as Java lowers it, with every set of characters it joins letters across`() {
        for (sigma in listOf(FinalSigma(FinalSigma.MID_WORD), ORACLE)) {
            val random = Random(919)
            val wrong = mutableListOf<String>()
            repeat(50_000) {
                val text = (1..(1 + random.nextInt(6))).joinToString("") { words[random.nextInt(words.size)] + separators[random.nextInt(separators.size)] }
                if (lowered(sigma, text) != CommonUnicode.lowercase(text)) wrong += "$text: Java ${CommonUnicode.lowercase(text)}, ours ${lowered(sigma, text)}"
            }
            assertTrue(wrong.isEmpty(), "${wrong.size} unlike Java's, such as:\n${wrong.take(10).joinToString("\n")}")
        }
    }

    @Test
    fun `the sigmas Neo4j lowers, read by Java's word breaks`() {
        // Neo4j 2026.10.1's rows, as the spec's case has them.
        val neo4j = mapOf(
            "ΟΔΟΣ" to "οδος", "ΑΣ." to "ας.", "ΣΑΣ Σ" to "σας σ", "ΑΣΑ" to "ασα", "ΟΔΥΣΣΕΥΣ" to "οδυσσευς", "A.Σ" to "a.ς", "ΑΣ'Β" to "ασ'β",
            "ΑΣ-Hello" to "ασ-hello", "ΑΣ1" to "ας1", "ΟΔΟΣ-1Σ" to "οδος-1σ", "ΑΣ1-Σ" to "ας1-σ", "ΑΣΣ-ΣΣ." to "ασσ-σς.",
            "Ελλάς-Σ-Σ," to "ελλάς-σ-ς,", "AΣ\u0301" to "aς\u0301", "ΚΟΣΜΟΣ (ΠΑΣ)" to "κοσμος (πας)",
        )
        for (sigma in listOf(FinalSigma(FinalSigma.MID_WORD), ORACLE)) {
            for ((text, lowered) in neo4j) assertEquals(lowered, lowered(sigma, text), text)
        }
    }

    @Test
    fun `a long run of letters and marks is read in time by an engine that backtracks, as Oracle's does`() {
        // A mark goes with the letter before it alone, so a run is read one way: read two ways too, as a token of its own, a run
        // of 1,500 letters and marks with no sigma to end it took Oracle minutes. So did `_` as a joiner and as a character between
        // letters too: 400 `a_` took Java's engine 20 s. Java's engine backtracks as Oracle's does.
        val runs = listOf("i\u0307".repeat(1500), "Α" + "i\u0307".repeat(1500), "Α" + "i\u0307".repeat(1500) + "Σ", "Α" + "\u0345".repeat(1500) + "!Σ", "ΑΣ" + "\u0345".repeat(1500), "Α" + "a\u0363".repeat(1500) + "!Σ", "ΑΣ".repeat(1200),
            "Α" + "1\u0301".repeat(1500), "Α" + "a-".repeat(1500) + "Σ", "Α" + "a-1".repeat(1000),
            "Α" + "a_".repeat(1500) + "!Σ", "ΑΣ" + "\u05D0\u05D0-".repeat(1000) + "!")
        // Java's engine recurses once for each repetition of a group, so it is given the stack a long run needs.
        var failed: Throwable? = null
        val thread = Thread(null, {
            failed = runCatching {
                for (sigma in listOf(FinalSigma(FinalSigma.MID_WORD), ORACLE)) {
                    for (text in runs) {
                        val started = System.nanoTime()
                        assertEquals(CommonUnicode.lowercase(text), lowered(sigma, text), text.take(12))
                        val ms = (System.nanoTime() - started) / 1_000_000
                        assertTrue(ms < 2_000, "${text.take(12)}… of ${text.length} took $ms ms")
                    }
                }
            }.exceptionOrNull()
        }, "long runs", 1L shl 28)
        thread.start()
        thread.join()
        failed?.let { throw it }
    }

    @Test
    fun `a sigma before an underscore, or before a letter with no case, lowers as Java lowers it`() {
        // Java joins two letters across one `_`, not two, and reads a cased letter after the sigma past letters with no case.
        val java = mapOf("ΑΣ__a" to "ας__a", "Α__Σ" to "α__σ", "ΑΣ_a" to "ασ_a", "ΑΣ\u05D0-a" to "ασ\u05D0-a", "ΑΣ\u05D0\u05D0.a" to "ασ\u05D0\u05D0.a")
        for (sigma in listOf(FinalSigma(FinalSigma.MID_WORD), ORACLE)) {
            for ((text, lowered) in java) {
                assertEquals(CommonUnicode.lowercase(text), lowered, text)
                assertEquals(lowered, lowered(sigma, text), text)
            }
        }
    }

    @Test
    fun `no character is read two ways, as a letter, a digit, a mark or one that stands between`() {
        // A character in two of the steps' classes reads a run two ways, which an engine that backtracks reads in as many ways as
        // the run has of them. A cased character is a letter too; the stores' `[:alpha:]` read as Java's `\p{Alpha}`.
        fun java(set: String) = Pattern.compile(set, Pattern.UNICODE_CHARACTER_CLASS)
        for ((midWord, marks) in listOf(FinalSigma.MID_WORD to FinalSigma.MARKS, FinalSigma.MID_WORD_COMMON to FinalSigma.MARKS_COMMON)) {
            val classes = listOf(java("[\\p{Alpha}\\p{Upper}\\p{Lower}]"), java("\\p{Digit}"), java("[‌‍$marks]"), java("[$midWord]"))
            val twice = (0..0x10FFFF).filter { it !in 0xD800..0xDFFF }.filter { cp ->
                val text = CommonUnicode.codePointText(cp)
                classes.count { it.matcher(text).matches() } > 1
            }
            assertTrue(twice.isEmpty(), twice.take(10).joinToString { "U+%04X".format(it) })
        }
    }

    @Test
    fun `Oracle's steps are within its 512 bytes of a regular expression`() {
        for (pattern in listOf(ORACLE.marked, ORACLE.unmarked)) assertTrue(pattern.encodeToByteArray().size <= 512, "${pattern.encodeToByteArray().size} bytes")
    }

    @Test
    fun `a text that holds the sigma's mark is lowered without the steps, so the mark it holds is kept`() {
        val postgres = PostgresCypherCompiler("g").compile("RETURN toLower(${'$'}p)", mapOf("p" to "ΑΣ")).sql
        assertTrue(postgres.contains("strpos(") && postgres.contains(", '${FinalSigma.MARK}') = 0 THEN "), postgres)
        // Written out where the session may not call the store's functions of casing, and in those functions alike.
        val oracle = OracleCypherCompiler("g").apply { casingStored = false }.compile("RETURN toLower(${'$'}p)", mapOf("p" to "ΑΣ")).sql
        assertTrue(oracle.contains(", '${FinalSigma.MARK}') = 0 THEN "), oracle)
        assertTrue(OracleCypherCompiler.casingFunctions("g").values.filter { "LOWER(" in it }.all { it.contains(", '${FinalSigma.MARK}') = 0 THEN ") })
    }

    @Test
    fun `Oracle cases a text that may grow past 4,000 bytes as a CLOB, as REPLACE cuts a VARCHAR2 off there`() {
        // ΐ uppers from 2 bytes to 6, and Ⱦ, İ and the mark take half as many bytes again.
        // Written out where the session may not call the store's functions of casing; else the VARCHAR2's function is so.
        val upper = OracleCypherCompiler("g").apply { casingStored = false }.compile("RETURN toUpper(${'$'}p)", mapOf("p" to "ß")).sql
        assertTrue(upper.contains("LENGTHB(") && upper.contains(") <= 1333 THEN "), upper)
        val lower = OracleCypherCompiler("g").apply { casingStored = false }.compile("RETURN toLower(${'$'}p)", mapOf("p" to "ΑΣ")).sql
        assertTrue(lower.contains("LENGTHB(") && lower.contains(") <= 2666 THEN "), lower)
        // Each function written in lines: read as one.
        val functions = OracleCypherCompiler.casingFunctions("g").mapValues { (_, text) -> text.replace(Regex("\n +"), " ") }
        assertTrue(functions.getValue("g_upper_short").contains("LENGTHB(p_text) <= 1333 THEN ") && "LENGTHB(" !in functions.getValue("g_upper"))
        assertTrue(functions.getValue("g_lower_short").contains("LENGTHB(p_text) <= 2666 THEN ") && "LENGTHB(" !in functions.getValue("g_lower"))
    }
}
