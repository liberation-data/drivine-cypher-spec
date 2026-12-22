package org.drivine.cypher.search

import org.drivine.cypher.api.FullTextSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The words an FTS5 index of a full-text index holds, and the query that asks it (liberation-data/drivine-cypher-spec#834). */
@OptIn(org.drivine.DrivineInternalApi::class)
class Fts5Test {

    private fun hex(word: String) = Fts5.token(word)

    @Test
    fun aWordIsTheLowerCaseHexOfItsUtf8() {
        assertEquals("6b697769", hex("kiwi"))
        assertEquals("c3a9636f6c65", hex("école"))
        assertEquals("e0a48fe0a495", hex("एक"))
        assertEquals("f09f9880", hex("😀"))
    }

    @Test
    fun theWordsAreAQuerysWordsLowerCasedWhatIsNotAWordBetweenThem() {
        assertEquals(listOf("graph", "databases", "snake_case", "école", "pn", "4471", "b").joinToString(" ") { hex(it) },
            FullTextSearch.words("Graph DATABASES, snake_case École PN-4471-B"))
        // A Hindi word keeps its vowel sign, Arabic-Indic digits are digits, as a term's expression reads them.
        assertEquals(listOf("एक", "किताब", "page", "٣٤").joinToString(" ") { hex(it) }, FullTextSearch.words("एक किताब page ٣٤"))
        assertEquals("", FullTextSearch.words(null))
        assertEquals("", FullTextSearch.words(" -- "))
    }

    @Test
    fun aPrefixOfAWordIsAPrefixOfItsTokenAtEveryCharacter() {
        for (word in listOf("kiwifruit", "écoles", "किताब", "a😀b")) {
            var i = 1
            while (i <= word.length) {
                val start = word.substring(0, i)
                if (!start.last().isHighSurrogate()) assertTrue(hex(word).startsWith(hex(start)), "$start of $word")
                i++
            }
        }
    }

    @Test
    fun aQueryIsItsScoringTermsOredItsRequiredOnesAndedAndItsExcludedOnesTakenAway() {
        fun q(query: String) = TextQuery.parse(query).fts5
        assertEquals("((\"${hex("soup")}\" OR \"${hex("kiwi")}\"))", q("soup kiwi"))
        assertEquals("((\"${hex("graph")} ${hex("data")}\"))", q("\"graph data\""))
        assertEquals("((\"${hex("kiw")}\" *))", q("kiw*"))
        assertEquals("((\"${hex("of")} ${hex("sou")}\" *))", q("of-sou*"))
        assertEquals("((\"${hex("short")}\" OR \"${hex("graph")}\") AND \"${hex("short")}\") NOT (\"${hex("data")}\")", q("+short graph -data"))
        assertEquals("((\"${hex("graph")}\")) NOT (\"${hex("data")}\" OR \"${hex("sou")}\" *)", q("graph -data NOT sou*"))
        assertEquals("(\"${hex("short")}\" OR \"${hex("graph")}\")", TextQuery.parse("+short graph -data").fts5Scored)
        assertEquals(listOf("\"${hex("short")}\"", "\"${hex("graph")}\""), TextQuery.parse("+short graph -data").scoredFts5)
    }
}
