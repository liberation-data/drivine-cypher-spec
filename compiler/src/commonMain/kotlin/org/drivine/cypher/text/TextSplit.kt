package org.drivine.cypher.text

/**
 * Cypher's `split` of a text by a list of separators, as Neo4j's `StringValue.split(List)` splits it
 * (liberation-data/drivine-cypher-spec#1007): the empty text is a list of itself; where a separator is the text, two empty
 * texts; where one is empty, the text with each of the others taken out, one after another in their order, cut at each
 * character, a character past U+FFFF one; else the text cut where the first separator found from where the last cut ended
 * is found, the earliest in the list where two are found at the same place. An empty list cuts nowhere.
 */
internal object TextSplit {

    fun byEach(text: String, separators: List<String>): List<String> {
        if (text.isEmpty()) return listOf(text)
        if (separators.any { it == text }) return listOf("", "")
        if (separators.any { it.isEmpty() }) {
            val left = separators.filter { it.isNotEmpty() }.fold(text) { t, separator -> t.replace(separator, "") }
            return CommonUnicode.codePoints(left).map(CommonUnicode::codePointText)
        }
        val parts = mutableListOf<String>()
        var offset = 0
        while (true) {
            var at = -1
            var found = ""
            for (separator in separators) {
                val index = text.indexOf(separator, offset)
                if (index != -1 && (at == -1 || index < at)) {
                    at = index
                    found = separator
                }
            }
            if (at == -1) break
            parts += text.substring(offset, at)
            offset = at + found.length
        }
        parts += text.substring(offset)
        return parts
    }
}
