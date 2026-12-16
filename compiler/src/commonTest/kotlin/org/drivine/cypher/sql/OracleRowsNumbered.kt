package org.drivine.cypher.sql

/**
 * The rows Oracle numbers first, in a `WITH *` of their own, where a group, or a `DISTINCT` it compiles to a `GROUP BY`, keys
 * a value that may be a number: each such key is read of its group's first row by that number, `1.0` then `1` giving `1.0`,
 * as Neo4j keeps the first row's kind, not the group's least `NUMBER` (drivine-cypher-spec#721).
 */
internal object OracleRowsNumbered {

    /** The rows' numbering, `ROWNUM` or `ROW_NUMBER() OVER (ORDER BY …)` where an order is seen, as the column it is. */
    private val numbering = Regex("""JSON_SCALAR\((ROWNUM|ROW_NUMBER\(\) OVER \([^)]*\))\) AS (c\d+)""")

    /** The rows' [numbering] in a statement, and the [column] the query that groups them reads each row's number as: `w4.c2`. */
    data class Numbered(val numbering: String, val column: String)

    /**
     * The one numbering of rows in [sql], and the column of the `WITH *` that holds it, as the query that groups reads it; null
     * where no rows are numbered so.
     */
    fun numbered(sql: String): Numbered? {
        val found = numbering.findAll(sql).toList()
        check(found.size <= 1) { "more than one numbering of rows: $sql" }
        val match = found.singleOrNull() ?: return null
        // The `WITH *` the numbering is in: `FROM (\n SELECT /*+ NO_MERGE */ * FROM ( … ) ) wN`, read to its close.
        val star = sql.lastIndexOf("SELECT /*+ NO_MERGE */ * FROM (", match.range.first)
        check(star >= 0) { "the rows are numbered in no WITH * of their own: $sql" }
        val open = sql.lastIndexOf('(', star)
        var depth = 0
        var quoted = false
        var at = open
        while (at < sql.length) {
            val c = sql[at]
            if (c == '\'') quoted = !quoted
            else if (!quoted && c == '(') depth++
            else if (!quoted && c == ')' && --depth == 0) break
            at++
        }
        val alias = Regex("""^\) (w\d+)\b""").find(sql.substring(at))?.groupValues?.get(1)
        checkNotNull(alias) { "the rows' WITH * has no alias: $sql" }
        return Numbered(match.groupValues[1], "$alias.${match.groupValues[2]}")
    }

    /** The number of the row the JSON [column] holds, read as a `NUMBER`, by which each key is read of its group's first row. */
    fun number(column: String) =
        "CASE WHEN DECODE(JSON_VALUE($column, '$.type()'), 'double', 'number', 'float', 'number', JSON_VALUE($column, '$.type()')) = 'number' THEN JSON_VALUE($column, '$' RETURNING NUMBER) END"

    /** That each `KEEP (DENSE_RANK FIRST …)` of [sql] orders by [first], and there is one at least. */
    fun keepsOnlyBy(sql: String, first: String): Boolean {
        val keeps = sql.split("KEEP (DENSE_RANK FIRST ORDER BY ").drop(1)
        return keeps.isNotEmpty() && keeps.all { it.startsWith("$first)") }
    }
}
