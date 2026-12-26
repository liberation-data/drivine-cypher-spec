package org.drivine.cypher.host

/**
 * `drivine_text(operation, text, …)`: SQLite's own `length`, `substr` and `replace` of a text, by its code points, as SQLite
 * gives them, but past a NUL (U+0000), where SQLite's own stop: compiled `size()`, `substring()`, `left()`, `right()` and
 * `replace()` call it where a text holds a NUL, and SQLite's own where none does (liberation-data/drivine-cypher-spec#927).
 * Neo4j reads a NUL as any other character. Null where the text or an argument is null.
 *
 * - `length(text)`: how many code points it holds.
 * - `substr(text, start)` and `substr(text, start, length)`: its code points from [start], as SQLite's `substr` reads its
 *   arguments: from 1, from the end where negative, and up to the start where the length is negative.
 * - `replace(text, search, replacement)`: each [search] in it, left to right, made [replacement]; the text as it is where
 *   [search] is the empty text, as SQLite's `REPLACE`.
 */
internal object HostText {

    fun text(args: HostArgs, count: Int, result: HostResult) {
        val operation = args.text(0) ?: return result.nullValue()
        if ((1 until count).any { args.isNull(it) }) return result.nullValue()
        val text = args.text(1)!!
        when (operation) {
            "length" -> result.long(codePoints(text).size.toLong())
            "substr" -> result.text(substr(text, args.long(2), if (count > 3) args.long(3) else null))
            "replace" -> {
                val search = args.text(2)!!
                result.text(if (search.isEmpty()) text else text.replace(search, args.text(3)!!))
            }
            else -> result.error("${org.drivine.cypher.store.SqliteFunctions.TEXT} takes length, substr or replace, not $operation.")
        }
    }

    /**
     * SQLite's `substr` of [text] by its code points (`func.c`'s `substrFunc`): [start] from 1, from the end where negative,
     * none being the first's place but one less; [length] to the end where null, and to the start where negative.
     */
    fun substr(text: String, start: Long, length: Long?): String {
        val cps = codePoints(text)
        val count = cps.size.toLong()
        var p1 = start
        var p2 = length ?: Int.MAX_VALUE.toLong()
        val negative = p2 < 0
        if (negative) p2 = -p2
        if (p1 < 0) {
            p1 += count
            if (p1 < 0) {
                if (p2 < 0) p2 = 0 else p2 += p1
                p1 = 0
            }
        } else if (p1 > 0) {
            p1--
        } else if (p2 > 0) {
            p2--
        }
        if (negative) {
            p1 -= p2
            if (p1 < 0) {
                p2 += p1
                p1 = 0
            }
        }
        if (p1 >= count || p2 <= 0) return ""
        val end = minOf(count, p1 + p2)
        val out = StringBuilder()
        for (i in p1.toInt() until end.toInt()) appendCodePoint(out, cps[i])
        return out.toString()
    }

    private fun codePoints(text: String): IntArray = org.drivine.cypher.text.CommonUnicode.codePoints(text)

    private fun appendCodePoint(out: StringBuilder, cp: Int) {
        if (cp < 0x10000) out.append(cp.toChar())
        else (cp - 0x10000).let { out.append((0xD800 + (it shr 10)).toChar()).append((0xDC00 + (it and 0x3FF)).toChar()) }
    }
}
