package org.drivine.cypher.store.migrate

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.OracleSql
import org.drivine.cypher.store.PostgresSql
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.migrate.LayoutMigration.Declaration
import org.drivine.cypher.store.migrate.LayoutMigration.Kind
import org.drivine.cypher.store.migrate.MigrationStatements.Table

/**
 * The statements of a repair pass ([LayoutRepair], liberation-data/drivine-cypher-spec#623): each store's read of the rows
 * that may hold what layout 1 wrote, so a repair of a graph of layout 2 reads those and not the graph. A superset: every
 * such row is read, and a few that [LayoutRepair.repair] then finds hold none, such as a text value that begins with `$`.
 *
 * A row is read where:
 * - it holds a name, or a map's key at any depth, that begins with one `$`, but a tag's `$t`;
 * - a property declared temporal, for its label or type, holds a text, or a list with one;
 * - a property declared a float holds a whole number, or a list with one: on Oracle a `NUMBER`, whole or not; or the
 *   text layout 1 saved NaN or an infinity as;
 * - a property declared bytes holds a text, or a list with a number past 127.
 */
@DrivineInternalApi
object RepairStatements {

    /** The kinds' words a tag's `$t` holds, as a regular expression's alternatives. */
    private val TAG_KINDS = Kind.entries.filter { it.temporal != null }.joinToString("|") { it.word }

    /** The texts layout 1 saved NaN and the infinities as, which a float's repair makes the float. */
    private val NON_FINITE = LayoutMigration.NON_FINITE.keys

    /**
     * Reads the rows of [table] after the id `$after` that may hold what layout 1 wrote, at most `$limit`, as
     * [MigrationStatements.readBatch] gives them.
     */
    fun readSuspects(statements: MigrationStatements, table: Table, declarations: List<Declaration>): String {
        val alias = "n"
        val suspect = (listOf(keys(statements, alias)) + declarations.map { declared(statements, table, alias, it) }).joinToString("\n    OR ", "(", ")")
        val batch = statements.readBatch(table)
        // The batch's FROM gets the alias, and its WHERE the suspicion.
        return batch.replaceFirst(Regex("""FROM (\S+)\n"""), "FROM $1 $alias\n")
            .let { Regex("""WHERE (\S+) > """).replaceFirst(it, Regex.escapeReplacement("WHERE $suspect\n  AND $alias.") + "\$1 > ") }
    }

    /**
     * Writes a row a repair changed, `$props`, to the row `$id` of [table], only where it still holds `$was`, the text the
     * repair read of it: a repair runs while the graph is in use, and a row an application wrote meanwhile is not written
     * over, but left as it is for the next repair to read again. The row's text is compared as the batch reads it: on
     * Postgres as `jsonb`, on Oracle as extended JSON's text, on SQLite as the text it holds.
     */
    fun update(statements: MigrationStatements, table: Table): String {
        val update = statements.update(table)
        val held = when (statements) {
            is MigrationStatements.Postgres -> "props = CAST(\$was AS jsonb)"
            is MigrationStatements.Oracle -> "DBMS_LOB.COMPARE(JSON_SERIALIZE(props RETURNING CLOB EXTENDED), TO_CLOB(\$was)) = 0"
            is MigrationStatements.Sqlite -> "props = \$was"
        }
        return "$update AND $held"
    }

    private fun labelled(statements: MigrationStatements, table: Table, alias: String, label: String): String = when {
        table == Table.EDGES -> "$alias.type = ${literal(label)}"
        statements is MigrationStatements.Postgres -> PostgresSql.hasLabel(alias, label)
        statements is MigrationStatements.Oracle -> OracleSql.hasLabel(alias, label)
        else -> SqliteSql.hasLabel(alias, label)
    }

    private fun literal(text: String) = "'${text.replace("'", "''")}'"

    /** A JSON path's member [name], quoted, as Postgres, Oracle and SQLite read one. */
    private fun member(name: String) = "\"${name.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /** Where a row holds a name or key of one `$`, but a tag's. */
    private fun keys(statements: MigrationStatements, alias: String): String = when (statements) {
        is MigrationStatements.Postgres ->
            "EXISTS (SELECT 1 FROM jsonb_object_keys($alias.props) k WHERE k LIKE '$%' AND k NOT LIKE '$$%')" +
                " OR jsonb_path_exists($alias.props, 'lax $.*.** ? (@.type() == \"object\").keyvalue() ? (@.key starts with \"$\" && !(@.key starts with \"$$\") && @.key != \"\$t\")')" +
                " OR jsonb_path_exists($alias.props, 'lax $.*.** ? (@.type() == \"object\" && exists(@.\"\$t\") && !(@.\"\$t\".type() == \"string\" && @.\"\$t\" like_regex \"^($TAG_KINDS)$\" && @.v.type() == \"string\"))')"
        // Oracle's JSON path names no key but by its name: a key of one `$` but `$t` is searched for in the row's text. A `$t`
        // at any depth whose object is no tag (its `$t` a kind's word, its `v` a text), found by the descendant path `$..*`,
        // and a top-level `$t`, which no tag is, are each read too (checked on Oracle 23: neither reads a tag, at any depth).
        is MigrationStatements.Oracle ->
            "REGEXP_LIKE(JSON_SERIALIZE($alias.props RETURNING CLOB), '\"\\$([^$\"t]|t[^\"]|\")')" +
                " OR JSON_EXISTS($alias.props, '$..*?(exists(@.\"\$t\") && !(@.\"\$t\".type() == \"string\" && (${TAG_KINDS.split("|").joinToString(" || ") { "@.\"\$t\" == \"$it\"" }}) && @.v.type() == \"string\"))')" +
                " OR JSON_EXISTS($alias.props, '$.\"\$t\"')"
        is MigrationStatements.Sqlite ->
            "EXISTS (SELECT 1 FROM json_tree($alias.props) t WHERE t.key LIKE '$%' AND t.key NOT LIKE '$$%'" +
                " AND NOT (t.key = '\$t' AND t.parent <> 0 AND t.type = 'text' AND t.atom IN (${TAG_KINDS.split("|").joinToString { literal(it) }})" +
                " AND EXISTS (SELECT 1 FROM json_tree($alias.props) v WHERE v.parent = t.parent AND v.key = 'v' AND v.type = 'text')))"
    }

    /**
     * Where a row of [declaration]'s label holds its property as layout 1 wrote it, under the name layout 2 holds it by: a
     * user's `$x` as `$$x`, which the repair reads as `$x`. Layout 1's own `$x` is read by [keys].
     */
    private fun declared(statements: MigrationStatements, table: Table, alias: String, declaration: Declaration): String {
        val name = ValueLayout.escape(declaration.property)
        val path = "$.${member(name)}"
        val held = when (statements) {
            is MigrationStatements.Postgres -> {
                val p = "$alias.props -> ${literal(name)}"
                when {
                    declaration.kind.temporal != null -> "jsonb_path_exists($alias.props, ${literal("lax $path ? (@.type() == \"string\")")})"
                    declaration.kind == Kind.FLOAT -> "($p)::text ~ '(^|[\\[ ])-?[0-9]+([,\\]]|$)'"
                    else -> "jsonb_path_exists($alias.props, ${literal("lax $path ? (@.type() == \"string\" || @ > 127)")})"
                }
            }
            is MigrationStatements.Oracle -> when {
                declaration.kind.temporal != null -> "JSON_EXISTS($alias.props, ${literal("$path?(@.type() == \"string\")")})"
                declaration.kind == Kind.FLOAT -> "JSON_EXISTS($alias.props, ${literal("$path?(@.type() == \"number\"${NON_FINITE.joinToString("") { " || @ == \"$it\"" }})")})"
                else -> "JSON_EXISTS($alias.props, ${literal("$path?(@.type() == \"string\" || @ > 127)")})"
            }
            is MigrationStatements.Sqlite -> {
                val type = when {
                    declaration.kind.temporal != null -> "e.type = 'text'"
                    declaration.kind == Kind.FLOAT -> "(e.type = 'integer' OR (e.type = 'text' AND e.atom IN (${NON_FINITE.joinToString { literal(it) }})))"
                    else -> "(e.type = 'text' OR (e.type = 'integer' AND e.value > 127))"
                }
                // A scalar, or a list's items: a tag's members are no items.
                "CASE json_type($alias.props, ${literal(path)}) WHEN 'array' THEN EXISTS (SELECT 1 FROM json_each($alias.props, ${literal(path)}) e WHERE $type)" +
                    " WHEN 'object' THEN 0 ELSE EXISTS (SELECT 1 FROM json_each($alias.props, ${literal(path)}) e WHERE $type) END"
            }
        }
        return "(${labelled(statements, table, alias, declaration.label)} AND $held)"
    }
}
