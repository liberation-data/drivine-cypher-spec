package org.drivine.cypher.text

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A map's key as `toString()` writes it, as Neo4j 2026.11.0 writes it in `cypher-shell` (liberation-data/drivine-cypher-spec#966):
 * each case's answer is Neo4j's, of `toString()` of a map with the key.
 */
class MapKeyTextTest {

    @Test
    fun `a key that is an identifier is written as it is`() {
        for (key in listOf("a", "_", "_x", "a_b", "a1", "Ab", "MATCH", "true", "null", "é", "日本", "x́")) {
            assertEquals(key, MapKeyText.of(key), key)
        }
    }

    @Test
    fun `a key that is no identifier is written between backticks`() {
        val cases = mapOf(
            "" to "``",
            "\$n" to "`\$n`",
            "1a" to "`1a`",
            "a b" to "`a b`",
            "a-b" to "`a-b`",
            "a.b" to "`a.b`",
            "ab\$" to "`ab\$`",
            "a·" to "`a·`",
            "·a" to "`·a`",
            "a‍b" to "`a‍b`",
            "́x" to "`́x`",
            "١" to "`١`",
            "😀" to "`😀`",
        )
        for ((key, text) in cases) assertEquals(text, MapKeyText.of(key), key)
    }

    @Test
    fun `a backtick in a key is doubled and a backslash written as the six characters of its escape`() {
        assertEquals("`a``b`", MapKeyText.of("a`b"))
        assertEquals("`a\\u005cb`", MapKeyText.of("a\\b"))
        assertEquals("`a\\u005c\\u005cb`", MapKeyText.of("a\\\\b"))
    }

    @Test
    fun `a character past the Basic Multilingual Plane is in no identifier, as Neo4j's tables hold none`() {
        assertEquals(false, MapKeyText.isIdentifier("a𐵰"))
        assertEquals(true, (MapKeyText.startRanges + MapKeyText.partRanges).all { it.last <= 0xFFFF })
    }
}
