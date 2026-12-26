package org.drivine.cypher.store

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.schema.SimilarityFunction

/**
 * The SQLite SQL the compiler writes that drivine4j's `org.drivine.backend.sqlite.SqliteSql` writes too, and the
 * expressions the store's DDL (`store.ddl.SqliteDdl`) makes its indexes over: drivine4j's calls these, so each is written
 * once.
 */
@DrivineInternalApi
object SqliteSql {

    /** [text] as a SQL string literal, its quotes doubled. SQLite reads a backslash in one as itself. */
    fun literal(text: String): String = "'${text.replace("'", "''")}'"

    /** [text] as JSON writes a string. */
    fun quoted(text: String): String = "\"${text.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    /** [alias]'s column [column]; the column of the table itself, as an index names it, for an empty alias. */
    fun column(alias: String, column: String): String = if (alias.isEmpty()) column else "$alias.$column"

    /**
     * Whether the node [alias] carries [label]: the test a partial index over the label's nodes is made with, so a
     * statement that makes it is answered by the index.
     */
    fun hasLabel(alias: String, label: String): String = holdsLabel(column(alias, "labels"), label)

    /** Whether the JSON array of labels [labels] holds [label]: the test [hasLabel] makes of a node's column, which compiled Cypher makes too. */
    fun holdsLabel(labels: String, label: String): String = "instr($labels, ${literal(quoted(label))}) > 0"

    /**
     * The value at [path], a literal, of the JSON [props] as text: a string as itself, anything else as its JSON, and
     * null as SQL's null. A range index or a uniqueness constraint is made over it.
     */
    fun propertyText(props: String, path: String): String =
        "(CASE json_type($props, $path) WHEN 'text' THEN $props ->> $path WHEN 'null' THEN NULL ELSE $props -> $path END)"

    /**
     * The path of the property [key] of a JSON object, as a literal: the key quoted, so a key with a dot in it is one
     * property and not a path into another. Refused when it is empty, which names no property.
     */
    fun path(key: String, suffix: String = ""): String {
        require(key.isNotEmpty()) { "A property name is empty: an empty name is no property a statement can read." }
        return literal("$.${quoted(key)}$suffix")
    }

    /**
     * The property [key] of the node or relationship [alias], read as text ([propertyText]). The stamp ([Stamps.PROPERTY])
     * is a column of its own. For an empty alias, the table's own column, as an index over the property names it.
     */
    fun property(alias: String, key: String): String =
        if (key == Stamps.PROPERTY) column(alias, "stamp") else propertyText(column(alias, "props"), path(key))

    /** [property], a temporal value's tag read as its text `v` (see [ValueLayout]): what a full-text search reads. */
    fun searchedProperty(alias: String, key: String): String {
        if (key == Stamps.PROPERTY) return property(alias, key)
        return "COALESCE(${column(alias, "props")} ->> ${path(key, ".${ValueLayout.TEXT}")}, ${property(alias, key)})"
    }

    /**
     * The class of the value at [path] of the JSON [json], as a range index or a uniqueness constraint holds it beside its
     * [indexKey]: a temporal value's tag's kind (`$t`), else `text`, `number` (an integer and a real as one) or `boolean`, or
     * the JSON's kind (`array`); null where there is no value. Two values are equal, as Neo4j has them, where their classes and
     * their keys are.
     */
    fun indexClass(json: String, path: String): String =
        "COALESCE($json ->> ${extended(path, ".\"${ValueLayout.KIND}\"")}, CASE json_type($json, $path) WHEN 'integer' THEN 'number' WHEN 'real' THEN 'number' " +
            "WHEN 'true' THEN 'boolean' WHEN 'false' THEN 'boolean' WHEN 'null' THEN NULL ELSE json_type($json, $path) END)"

    /**
     * The key of the value at [path] of the JSON [json], beside its [indexClass]: a temporal value's tag's sort key `s`, or
     * its text `v` where it has none, a duration's; any other value as `->>` reads it, which SQLite compares as Neo4j does
     * within a class, the integer 1 equal to the real 1.0, and each integer exactly. A list's is its JSON text, which differs
     * where its items don't (`[1.0]` and `[1]`), so a lookup lets a list past it by its class and compares it as JSON
     * (`SqliteCypherCompiler.indexedEqualityOfAny`, liberation-data/drivine-cypher-spec#354).
     */
    fun indexKey(json: String, path: String): String =
        "COALESCE($json ->> ${extended(path, ".${ValueLayout.KEY}")}, $json ->> ${extended(path, ".${ValueLayout.TEXT}")}, $json ->> $path)"

    /** [indexClass] of the JSON value [json] itself, as a statement compares a value with a property its index holds. */
    fun valueClass(json: String): String = indexClass(json, "'$'")

    /** [indexKey] of the JSON value [json] itself, as a statement compares a value with a property its index holds. */
    fun valueKey(json: String): String = indexKey(json, "'$'")

    /** The literal JSON path [path] with [step] after it. */
    private fun extended(path: String, step: String): String = path.removeSuffix("'") + step.replace("'", "''") + "'"

    /**
     * The text a full-text search reads of [alias]: its properties [keys], each as text, a space between them, in lower case
     * by the module's [SqliteFunctions.LOWER] (`HostFunctions.lower`), as [SqliteFunctions.FTS_WORDS] lowers an index's words. A property it does not have is no text.
     */
    fun searchedText(alias: String, keys: List<String>): String = "${SqliteFunctions.LOWER}(${joinedText(alias, keys)})"

    /**
     * The statements that bring the FTS5 side table [side] of a full-text index on [label]'s [keys] up to date with the nodes
     * its queue ([fullTextQueue]) names (drivine-cypher-spec#834): each queued node's row taken out of it, each that still holds
     * the label written again of its words ([SqliteFunctions.FTS_WORDS]), and the queue emptied. Run before a search (a
     * SQLite search plan's `catchUp`, `org.drivine.cypher.api.SearchPlan`), and as the index is made: the triggers on the node table queue a node whose text may have changed, and can call no function a
     * library registers, so a store a plain `sqlite3` writes is caught up here. Safe to run again: a row is taken out before
     * it is written.
     */
    fun fullTextCatchUp(nodes: String, side: String, label: String, keys: List<String>): List<String> = listOf(
        "DELETE FROM $side WHERE rowid IN (SELECT nid FROM ${fullTextQueue(side)})",
        "INSERT INTO $side (rowid, w) SELECT c.nid, ${SqliteFunctions.FTS_WORDS}(${joinedText("c", keys)}) FROM $nodes c " +
            "JOIN ${fullTextQueue(side)} d ON d.nid = c.nid WHERE ${holdsLabel("c.labels", label)}",
        "DELETE FROM ${fullTextQueue(side)}",
    )

    /** The queue of the nodes whose embedding the vector side table [side] is behind on, which the node table's triggers fill. */
    fun vectorQueue(side: String): String = "${side}_q"

    /** Whether the vector side table [side] is behind the nodes: a node queued that [vectorCatchUp] hasn't packed yet. */
    fun vectorBehind(side: String): String = "SELECT EXISTS (SELECT 1 FROM ${vectorQueue(side)})"

    /**
     * What packs the embedding [key] of each node of [label] queued for the vector side table [side], of [dimensions] values,
     * then empties the queue (drivine-cypher-spec#834): a library runs it before a vector search where [vectorBehind] tells.
     * A node whose property isn't a list of numbers of that size gets no row. A search is right without it, reading a queued
     * node's JSON; it only keeps the queue short. The queued nodes are read from the queue, by SQLite's `CROSS JOIN`, which keeps
     * the order written: joined the other way, SQLite read every node to pack 100 queued of 300,000, in 32 s.
     */
    fun vectorCatchUp(nodes: String, side: String, label: String, key: String, dimensions: Int): List<String> = listOf(
        "DELETE FROM $side WHERE nid IN (SELECT nid FROM ${vectorQueue(side)})",
        "INSERT INTO $side (nid, embedding) SELECT p.nid, p.e FROM (SELECT c.nid, ${SqliteFunctions.VECTOR_PACK}(${column("c", "props")} -> ${path(key)}, $dimensions) AS e " +
            "FROM ${vectorQueue(side)} q CROSS JOIN $nodes c ON c.nid = q.nid WHERE ${holdsLabel("c.labels", label)}) p WHERE p.e IS NOT NULL",
        "DELETE FROM ${vectorQueue(side)}",
    )

    /**
     * The trigger that packs a node's embedding in the statement that writes it, on a connection that makes it (phase 2 (b) of
     * drivine-cypher-spec#834): a `TEMP` trigger on the queue `<side>_q` of the vector side table [side], which the store's own
     * triggers fill as a node of [label] is written, taking the node's old row out and packing its embedding [key] of
     * [dimensions] values as [vectorCatchUp] does, so the bytes are the same, and taking the node off the queue only where a
     * row was packed: a node replaced in place with no embedding, where no delete trigger took its row out, keeps no old one. So the
     * queue stays empty on a library's own writes, and a search reads no JSON; a node whose property isn't such a list stays
     * queued for the catch-up, as does every write through a connection without it, a plain `sqlite3`'s, and a node written while
     * it is queued already: the store's trigger then inserts nothing into the queue (`INSERT OR IGNORE`), so this one doesn't fire.
     *
     * It is on the queue, not the node table, as SQLite fires a `TEMP` trigger before the store's own, whatever the order
     * they were made in: one on the node table would pack before the store's trigger took the row out again. It fires only while
     * the graph's [catalog] records the index at [dimensions] and as a side table ([SqliteDdl.VECTOR_FORM]), its `WHEN`: an
     * index made again at another size, or in a later form, by another connection, keeps the side table's name, and the queue's
     * trigger, bound to the new table, would otherwise pack at the old size or into a table of another form, or, beside the new
     * size's trigger after the packers run again, take out the row that one packed. The
     * size in its name makes the packers run again after that a trigger of its own. It is the connection's alone and changes
     * nothing in the store. A library runs the triggers [org.drivine.cypher.store.ddl.SqliteDdl.vectorPackers] builds from the
     * catalog, in SQL; this is the one it builds, written once in Kotlin to pin it by.
     */
    fun vectorPacker(nodes: String, catalog: String, side: String, label: String, key: String, dimensions: Int): String =
        "CREATE TEMP TRIGGER IF NOT EXISTS ${side}_pack_$dimensions AFTER INSERT ON main.${vectorQueue(side)} " +
            "WHEN EXISTS (SELECT 1 FROM $catalog WHERE kind = 'VECTOR_INDEX' AND object_name = ${literal(side)} AND details ->> '$.${SqlStoreDdl.FORM}' = ${SqliteDdl.VECTOR_FORM} " +
            "AND details ->> '$.dimensions' = $dimensions) BEGIN\n" +
            "    DELETE FROM $side WHERE nid = new.nid;\n" +
            "    INSERT OR REPLACE INTO $side (nid, embedding) SELECT p.nid, p.e FROM (SELECT c.nid, ${SqliteFunctions.VECTOR_PACK}(${column("c", "props")} -> ${path(key)}, $dimensions) AS e " +
            "FROM $nodes c WHERE c.nid = new.nid AND ${holdsLabel("c.labels", label)}) p WHERE p.e IS NOT NULL;\n" +
            "    DELETE FROM ${vectorQueue(side)} WHERE nid = new.nid AND EXISTS (SELECT 1 FROM $side WHERE nid = new.nid);\n" +
            "END"

    /** The queue of the nodes whose text the side table [side] is behind on, which the node table's triggers fill. */
    fun fullTextQueue(side: String): String = "${side}_q"

    /** Whether the side table [side] is behind the nodes: a node queued that [fullTextCatchUp] hasn't written yet. */
    fun fullTextBehind(side: String): String = "SELECT EXISTS (SELECT 1 FROM ${fullTextQueue(side)})"

    /**
     * Whether the side table [side] is behind, as [fullTextBehind] tells, or its words were read by other tables than this
     * version's: its record in [catalog] keeps the tables' version (`details.words`, `SearchText.tablesVersion`) of another,
     * or none, as an index made before it was kept does (liberation-data/drivine-cypher-spec#940).
     */
    fun fullTextBehind(side: String, catalog: String): String =
        "SELECT EXISTS (SELECT 1 FROM ${fullTextQueue(side)}) OR EXISTS (SELECT 1 FROM $catalog WHERE ${staleWords(side)})"

    /**
     * What a search runs before [fullTextCatchUp] where [fullTextBehind] tells: where the side table [side]'s words were read by
     * other tables than this version's, every node of [label] is queued, so the catch-up reads its words again, and the
     * record in [catalog] is given this version's. A search pays for it once after the tables move, as an index made anew
     * would; the queue is the one the catch-up already empties (liberation-data/drivine-cypher-spec#940).
     */
    fun fullTextRetokenized(nodes: String, side: String, label: String, catalog: String): List<String> = listOf(
        "INSERT OR IGNORE INTO ${fullTextQueue(side)} (nid) SELECT c.nid FROM $nodes c WHERE ${holdsLabel("c.labels", label)} " +
            "AND EXISTS (SELECT 1 FROM $catalog WHERE ${staleWords(side)})",
        "UPDATE $catalog SET details = json_set(details, '$.words', ${literal(org.drivine.cypher.text.SearchText.tablesVersion)}) WHERE ${staleWords(side)}",
    )

    /**
     * Whether a record of [side]'s index keeps no tables' version, or one of an earlier release than this version's, or of the
     * same release and other tables: never one of a later release, which a library of a later version wrote, so two
     * versions sharing a store don't read each other's words again on every search (`SearchText.tablesVersion`).
     */
    private fun staleWords(side: String): String {
        val words = "(details ->> '$.words')"
        val release = "CAST(substr($words, 1, instr($words, ':') - 1) AS INTEGER)"
        val ours = org.drivine.cypher.text.SearchText
        return "kind = 'FULLTEXT_INDEX' AND object_name = ${literal(side)} AND ($words IS NULL OR $release < ${ours.tablesRelease} " +
            "OR ($release = ${ours.tablesRelease} AND $words IS NOT ${literal(ours.tablesVersion)}))"
    }

    /** [searchedText] before it is lowered: what a full-text search measures a text's length by (drivine4j#604). */
    fun joinedText(alias: String, keys: List<String>): String =
        keys.joinToString(" || ' ' || ") { "COALESCE(${searchedProperty(alias, it)}, '')" }

    /**
     * The property [key] of [alias] as a number where one is stored, and null for anything else: what the schema marker is
     * ordered by (`store.marker`), so a marker whose moment is not a number is read as never applied.
     */
    fun number(alias: String, key: String): String =
        "(CASE WHEN json_type(${column(alias, "props")}, ${path(key)}) IN ('integer', 'real') THEN ${column(alias, "props")} ->> ${path(key)} END)"

    /** The labels of a node that carries [label] alone, as a literal of the JSON array they are stored as. */
    fun labelArray(label: String): String = literal("[${quoted(label)}]")

    /** Whether the node [alias] carries every one of [labels], each a test of its own. */
    fun hasLabels(alias: String, labels: List<String>): String {
        require(labels.isNotEmpty()) { "A node is tested for one label or more." }
        return labels.joinToString(" AND ") { hasLabel(alias, it) }
    }

    /** The JSON of the property [key] of the node or relationship [alias], as text: `'"Ada"'` for a string. */
    fun value(alias: String, key: String): String = "(${column(alias, "props")} -> ${path(key)})"

    /** The JSON type of the property [key] of [alias], as SQLite names it (`'text'`, `'array'`…); null where there is none. */
    fun type(alias: String, key: String): String = "json_type(${column(alias, "props")}, ${path(key)})"

    /** Whether [alias] holds an embedding of [dimensions] under [key]: a search measures only those. */
    fun holdsEmbedding(alias: String, key: String, dimensions: Int): String =
        "${type(alias, key)} = 'array' AND json_array_length(${column(alias, "props")}, ${path(key)}) = $dimensions"

    /**
     * The score the graph engines give the embedding under [key] of [alias] against the vector [vector], by [similarity]: in
     * `[0, 1]`, higher the nearer, as `PostgresSql.score` gives it, measured by the module's [SqliteFunctions.SIMILARITY] (`HostFunctions.similarity`, #834).
     */
    fun score(alias: String, key: String, similarity: SimilarityFunction, vector: String): String =
        "${SqliteFunctions.SIMILARITY}(${value(alias, key)}, $vector, ${literal(similarity.name)})"

    /**
     * The ids bound as [parameter], a JSON array of each id's JSON text, as rows: each id's class and key, `id_class` and `id_key`,
     * as [IdSql.hasIdIn] reads them, so the index over a node's id ([IndexKey.column]) answers a join on them, beside its place
     * in the array, `pos`, counted from 0.
     */
    fun placedIds(parameter: String): String =
        "SELECT ${valueClass("v.value")} AS id_class, ${valueKey("v.value")} AS id_key, v.key AS pos FROM json_each($parameter) v"

    /** A JSON object of [entries] whose values are put in as the SQL values they are, a text as a string, each laid out under its key. */
    fun plainObject(entries: List<Pair<String, String>>): String =
        entries.joinToString(",\n    ", "json_object(\n    ", ")") { (key, value) -> "${literal(key)}, ${value.replace("\n", "\n    ")}" }

    /** The JSON array of [value] over the rows a query reads, in [order]. */
    fun arrayOf(value: String, order: String): String = "json_group_array($value ORDER BY $order)"
}
