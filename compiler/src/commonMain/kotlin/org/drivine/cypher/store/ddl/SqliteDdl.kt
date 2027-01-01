package org.drivine.cypher.store.ddl

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.marker.SchemaMarker
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.SqliteSql.hasLabel
import org.drivine.schema.ConstraintSpec
import org.drivine.schema.FullTextIndexSpec
import org.drivine.schema.IndexSpec
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SchemaItemSpec
import org.drivine.schema.TextIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.VectorIndexSpec

/**
 * A graph as SQLite keeps it: the tables of a [SqlStoreDdl], with `labels`, `props` and a relationship's `props` as JSON
 * text, so that each library reads the same file as it is; and its indexes and constraints.
 *
 * There is no index over the labels: SQLite has none that answers whether a JSON array holds a value. A label is tested on
 * the text of the array ([SqliteSql.hasLabel]), which a partial index answers for the nodes of a label:
 *
 * - a range index is `((props read as text)) WHERE instr(labels, '"L"') > 0`, which a statement reads a property and
 *   tests a label as ([SqliteSql.propertyText]), so the planner sees the index holds the nodes it asks for;
 * - a uniqueness constraint is that index made `UNIQUE`. A node without the property reads it as null, which a unique index
 *   does not hold, so it is not constrained, as on the graph engines; and it finds a node as a range index does, so no range
 *   index is made beside it.
 *
 * A vector index is a side table of its label's nodes' embeddings, packed, and a full-text index an FTS5 side table of their
 * words, each kept by triggers ([createIndex], drivine-cypher-spec#834).
 *
 * Every statement here is safe to run again, so the store is made by running them all where [made] finds it is not all
 * there. A node's `nid` and a relationship's `eid` are `AUTOINCREMENT` keys, so an id is never given again once its row is
 * deleted, as Oracle's and Postgres's identity keys are never given again (drivine4j#713).
 */
@DrivineInternalApi
class SqliteDdl(name: String) : SqlStoreDdl(name, ENGINE, MAX_OBJECT_NAME) {

    /** What makes the store, when it is not there. */
    val ddl: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS $nodes (
            nid    INTEGER PRIMARY KEY AUTOINCREMENT,
            labels TEXT NOT NULL,
            props  TEXT NOT NULL,
            stamp  TEXT,
            words  TEXT
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS $edges (
            eid   INTEGER PRIMARY KEY AUTOINCREMENT,
            src   INTEGER NOT NULL REFERENCES $nodes (nid) ON DELETE CASCADE,
            dst   INTEGER NOT NULL REFERENCES $nodes (nid) ON DELETE CASCADE,
            type  TEXT NOT NULL,
            props TEXT NOT NULL DEFAULT '{}'
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS $catalog (
            kind        TEXT NOT NULL,
            label       TEXT NOT NULL,
            properties  TEXT NOT NULL,
            name        TEXT,
            object_name TEXT,
            details     TEXT NOT NULL,
            PRIMARY KEY (kind, label, properties)
        )
        """,
        "CREATE INDEX IF NOT EXISTS ${name}_edge_src ON $edges (src, type)",
        "CREATE INDEX IF NOT EXISTS ${name}_edge_dst ON $edges (dst, type)",
        """
        CREATE TABLE IF NOT EXISTS $counts (
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            n    INTEGER NOT NULL,
            PRIMARY KEY (kind, name)
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS $countDeltas (
            id   INTEGER PRIMARY KEY AUTOINCREMENT,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            d    INTEGER NOT NULL
        )
        """,
        "CREATE INDEX IF NOT EXISTS $countDeltasIndex ON $countDeltas (kind, name)",
        lockTable,
        lockSeed,
    ).map { it.trimIndent() }

    /**
     * An index of each of Drivine's own two labels, the store stamp's and the schema marker's, over the test their statements
     * already make, so opening a store reads those few nodes through them and not every node: a store of 1.46 million
     * nodes opened in 0.1 s, not 1.2 s to 4.6 s (liberation-data/drivine-cypher-spec#936). Each holds a row or a few. They are
     * named as the base indexes are, not as a layout's generated objects ([org.drivine.cypher.store.marker.StoreLayout]), so
     * an earlier version of Drivine opens a store that has them as one that hasn't. The marker's is `_node_marker`, not
     * `_node_schema`, which is the [catalog] of a graph named `<name>_node` in the same file.
     *
     * They are not in the [ddl], so a store [made] before them is still made, and a connection that may only read the file
     * opens it as before. A library runs them after the store is made or found, where [indexesMade] finds fewer than
     * there are, and carries on where SQLite refuses the write (`SQLITE_READONLY`, `SQLITE_BUSY`, `SQLITE_LOCKED`): the
     * store is read as it is, without them, until a connection that writes makes them.
     */
    val openIndexes: List<String> = listOf(
        "CREATE INDEX IF NOT EXISTS ${name}_node_store ON $nodes (nid) WHERE ${hasLabel("", StoreStamp.LABEL)}",
        "CREATE INDEX IF NOT EXISTS ${name}_node_marker ON $nodes (nid) WHERE ${hasLabel("", SchemaMarker.LABEL)}",
    )

    /** How many of the [openIndexes] are there, by name in any case: a library runs them only where it is fewer. */
    val indexesMade: String = openIndexes.map { madeName(it)!! }
        .joinToString(", ", "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND lower(name) IN (", ")") { "'$it'" }

    /** The store's write floor, one row: the write level a client writes at to write to it ([raiseFloor]). */
    val floor: String = "${name}_floor"

    /**
     * What raises the store's write floor to [org.drivine.cypher.store.marker.LayoutGate.WRITES], before a statement that may
     * write a moment in a time zone by name, which an earlier client would write back with its zone lost (#255): the floor's
     * table and row, and a trigger on each update of the node and the relationship tables that calls
     * [org.drivine.cypher.store.SqliteFunctions.WRITES_FUNCTION], which an earlier client hasn't, so its updates fail as SQLite
     * prepares them ("no such function"), an insert that updates on a conflict among them (the schema marker's `merge`), and its reads, inserts and deletes, which lose no zone, go on. Each is safe to run again; a library runs them once for each
     * store in each process, remembered as raised only once the transaction they ran in commits, as one rolled back leaves no
     * floor. Made only as a store first may hold such a moment, so a store that never does is as it was, its
     * `made` and its read-only opens too.
     */
    val raiseFloor: List<String> get() = listOf(
        "CREATE TABLE IF NOT EXISTS $floor (writes INTEGER NOT NULL)",
        "INSERT INTO $floor (writes) SELECT ${org.drivine.cypher.store.marker.LayoutGate.WRITES} WHERE NOT EXISTS (SELECT 1 FROM $floor)",
        "UPDATE $floor SET writes = ${org.drivine.cypher.store.marker.LayoutGate.WRITES} WHERE writes < ${org.drivine.cypher.store.marker.LayoutGate.WRITES}",
    ) + listOf(nodes to "n", edges to "e").map { (table, t) ->
        // On an update alone: what loses a moment's zone is an earlier client writing the moment back, which updates it. Its
        // inserts and deletes lose none, and SQLite refuses a statement whose trigger calls a function it hasn't as it prepares
        // it, whatever rows it changes, so a trigger on an insert would refuse drivine4j's no-op stamp of the store too
        // (`assignIfAbsent`, run as it opens one), and with it every read.
        "CREATE TRIGGER IF NOT EXISTS ${floor}_${t}u BEFORE UPDATE ON $table BEGIN SELECT ${org.drivine.cypher.store.SqliteFunctions.WRITES_FUNCTION}(); END"
    }

    override val lockTable: String get() = "CREATE TABLE IF NOT EXISTS $lock (name TEXT PRIMARY KEY)"

    override val lockSeed: String get() = "INSERT OR IGNORE INTO $lock (name) VALUES ('$lockRow')"

    /** `drivine_lower_copies` lowers by the module's `drivine_lower`, so the copies' record holds its version. */
    override val copiesLoweredByModule: Boolean get() = true

    /**
     * Counts what of the [ddl] makes is there: each table and index, by its name in any case. A user who may only read the
     * file, or a connection with `query_only` set, is refused a `CREATE ... IF NOT EXISTS` even over a table that is there,
     * so the store is looked for first: where the count is the [ddl]'s size, nothing is made.
     *
     * The count is [REUSES_IDS] where the table of nodes or of relationships is there and was made without `AUTOINCREMENT`,
     * as SQLite keeps the statement that made it: one look finds both. It looks for `KEY AUTOINCREMENT`, so that a graph
     * whose name holds the word is not taken for one made with it. Such a store is refused, naming its file ([FILE]).
     */
    val made: String = run {
        // A statement that makes nothing, the lock table's row, is there where the rest are: the [ddl] made them together.
        val making = ddl.mapNotNull(::madeName)
        val names = making.joinToString(", ") { "'$it'" }
        val rows = ddl.size - making.size
        val keyed = listOf(nodes, edges).joinToString(", ") { "'${it.lowercase()}'" }
        "SELECT CASE WHEN EXISTS (SELECT 1 FROM sqlite_master WHERE type = 'table' AND lower(name) IN ($keyed) AND sql NOT LIKE '%KEY AUTOINCREMENT%')" +
            " THEN $REUSES_IDS ELSE COUNT(*)${if (rows > 0) " + $rows" else ""} END FROM sqlite_master WHERE lower(name) IN ($names)"
    }

    /** The name, in lower case, of what [statement] makes `IF NOT EXISTS`, as [made] and [indexesMade] look for it; null for a statement that makes nothing. */
    private fun madeName(statement: String): String? = Regex("IF NOT EXISTS (\\w+)").find(statement)?.groupValues?.get(1)?.lowercase()

    /** [text] as a schema statement, as drivine4j's grammar gave it. */
    private fun statement(text: String): String = text.trimIndent()

    /** [text] as schema statements, after those that make the store when it is not there. */
    private fun statements(vararg text: String): List<DdlStatement> = (ddl + text).map { DdlStatement.Text(statement(it)) }

    /**
     * Records [spec] as made, as [objectName] (null for one nothing was made for), unless it is recorded already. Two
     * processes recording it at once record it once.
     */
    private fun recorded(spec: SchemaItemSpec, objectName: String?, details: String = "{}"): String = """
        INSERT INTO $catalog (kind, label, properties, name, object_name, details)
        VALUES (${literal(spec.kind.name)}, ${literal(spec.label)}, ${literal(json(spec.properties))}, ${literal(spec.effectiveName)}, ${objectName?.let(::literal) ?: "NULL"}, ${literal(formed(details, currentForm(spec.kind)))})
        ON CONFLICT (kind, label, properties) DO NOTHING
    """

    /**
     * Forgets [item], and drops the index it was made as. SQLite has no block to read the record's object in, so the index
     * is named again from the item's kind, label and properties, as this version names it. A vector index's and a full-text
     * index's side tables are dropped before, by [dropIndex].
     */
    private fun forgotten(item: CatalogItem): List<DdlStatement> {
        val kind = when (item.kind) {
            SchemaItemKind.RANGE_INDEX -> RANGE
            SchemaItemKind.UNIQUENESS_CONSTRAINT -> UNIQUE
            else -> null
        }
        return listOfNotNull(
            kind?.let { statement("DROP INDEX IF EXISTS ${objectName(it, listOf(item.label) + item.properties)}") },
            statement("DELETE FROM $catalog WHERE ${recordOf(item)}"),
        ).map { DdlStatement.Text(it) }
    }

    override fun aliased(item: CatalogItem, aliases: List<String>): String {
        val details = if (aliases.isEmpty()) "json_remove(details, '$.$ALIASES')" else "json_set(details, '$.$ALIASES', json(${literal(aliasesJson(aliases))}))"
        return statement("UPDATE $catalog SET details = $details WHERE ${recordOf(item)}")
    }

    /**
     * The partial index over [properties] of the nodes of [label]: each property as a statement reads it, and the test of
     * the label a statement makes, both of the table's own columns.
     */
    private fun over(label: String, properties: List<String>): String =
        "$nodes (${indexColumns(properties).joinToString(", ")}) WHERE ${hasLabel("", label)}"

    /**
     * The columns of a range index's or a uniqueness constraint's index over the stored [keys], in order, each key's class
     * and then its key, as the module writes them: what the store's schema compares the columns it finds with.
     */
    fun indexColumns(keys: List<String>): List<String> =
        keys.flatMap { listOf(SqliteSql.indexClass("props", SqliteSql.path(it)), SqliteSql.indexKey("props", SqliteSql.path(it))) }

    override fun createIndex(spec: IndexSpec, existing: CatalogItem?): List<DdlStatement> = when (spec) {
        is RangeIndexSpec -> {
            val name = objectName(RANGE, listOf(spec.label) + spec.properties)
            statements("CREATE INDEX IF NOT EXISTS $name ON ${over(spec.label, spec.keys)}", recorded(spec, name))
        }
        // A side table of each node's embedding, packed, which a search reads in place of its JSON (drivine-cypher-spec#834): see [vector].
        is VectorIndexSpec -> vectors(spec.label, spec.property).let { side ->
            statements(*vector(spec, side).toTypedArray(), recorded(spec, side, vectorDetails(spec)))
        }
        // An FTS5 side table that narrows a search and counts its words (drivine-cypher-spec#834): see [fullText].
        is FullTextIndexSpec -> texts(spec.label, spec.properties).let { side ->
            statements(*fullText(spec, side).toTypedArray(), recorded(spec, side, analyzerDetails(spec.analyzer)))
        }
        is TextIndexSpec -> throw unsupportedTextIndex(spec, engine)
    }

    /**
     * A vector index of an earlier form is a record alone: its side table is made as [createIndex] makes it, every node of its
     * label queued, and the record names the table and says [VECTOR_FORM], keeping its name.
     */
    override fun builtInPlace(spec: IndexSpec, found: CatalogItem): List<DdlStatement>? = (spec as? VectorIndexSpec)?.let {
        val side = vectors(spec.label, spec.property)
        // The store's tables stand already, as its record does: no create of them goes first. The record is [remade], so it
        // keeps its name and its aliases.
        (vector(spec, side).map { statement(it) } + remade(found, side)).map { DdlStatement.Text(it) }
    }

    override fun dropIndex(item: CatalogItem): List<DdlStatement> = when (item.kind) {
        SchemaItemKind.FULLTEXT_INDEX -> fullTextDropped(texts(item.label, item.properties))
        SchemaItemKind.VECTOR_INDEX -> vectorDropped(vectors(item.label, item.properties.single()))
        else -> emptyList()
    } + forgotten(item)

    /**
     * A full-text index is made in [FULL_TEXT_FORM], as an FTS5 side table; a vector index in [VECTOR_FORM], as a side table of
     * packed embeddings; every other item in [CURRENT_FORM].
     */
    override fun currentForm(kind: SchemaItemKind): Int = when (kind) {
        SchemaItemKind.FULLTEXT_INDEX -> FULL_TEXT_FORM
        SchemaItemKind.VECTOR_INDEX -> VECTOR_FORM
        else -> CURRENT_FORM
    }

    /**
     * What makes the vector index [spec] as the side table [side] (drivine-cypher-spec#834), each statement safe to run again:
     * - [side], each node's embedding of the index's label packed (`drivine_vector_pack`: a byte of its form, then each value a
     *   32-bit float), by its `nid`, which a search reads in place of the JSON. The JSON in the node's `props` is still the
     *   value; this is kept from it, as Oracle's vector side table is. A node whose property isn't a list of the index's size
     *   has no row, and so is no candidate, as on every store.
     * - `<side>_q` ([SqliteSql.vectorQueue]), the nodes whose embedding may have changed and is not packed into [side] yet.
     * - Triggers on the node table, of SQL alone, as the full-text index's are, so a plain `sqlite3` still writes the store:
     *   they queue a node of the label written, take a changed one's row out of [side], and forget a deleted one.
     * Every node of the label [side] doesn't hold is queued, so the catch-up before a search packs them: an index made over
     * nodes already there, or over a record of form 2, which made no table, is filled so, once. Where any of its triggers
     * was gone, [side] is emptied first ([triggersMissing]), so the rows of nodes written meanwhile are packed again too.
     */
    private fun vector(spec: VectorIndexSpec, side: String): List<String> {
        val queue = SqliteSql.vectorQueue(side)
        fun labelled(row: String) = SqliteSql.holdsLabel("$row.labels", spec.label)
        return listOf(
            "CREATE TABLE IF NOT EXISTS $side (nid INTEGER PRIMARY KEY REFERENCES $nodes (nid) ON DELETE CASCADE, embedding BLOB NOT NULL)",
            "CREATE TABLE IF NOT EXISTS $queue (nid INTEGER PRIMARY KEY)",
            "DELETE FROM $side WHERE ${triggersMissing(side)}",
            "INSERT OR IGNORE INTO $queue (nid) SELECT c.nid FROM $nodes c WHERE ${labelled("c")} AND NOT EXISTS (SELECT 1 FROM $side WHERE nid = c.nid)",
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_i AFTER INSERT ON $nodes WHEN ${labelled("new")} BEGIN
                    INSERT OR IGNORE INTO $queue (nid) VALUES (new.nid);
                END
            """,
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_d AFTER DELETE ON $nodes WHEN ${labelled("old")} BEGIN
                    DELETE FROM $side WHERE nid = old.nid;
                    DELETE FROM $queue WHERE nid = old.nid;
                END
            """,
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_u AFTER UPDATE OF labels, props ON $nodes WHEN ${labelled("old")} OR ${labelled("new")} BEGIN
                    DELETE FROM $side WHERE nid = old.nid;
                    INSERT OR IGNORE INTO $queue (nid) SELECT new.nid WHERE ${labelled("new")};
                    DELETE FROM $queue WHERE nid = old.nid AND NOT ${labelled("new")};
                END
            """,
        )
    }

    /** What drops the vector index whose side table is [side]: its triggers and its tables. */
    private fun vectorDropped(side: String): List<DdlStatement> = listOf(
        "DROP TRIGGER IF EXISTS ${side}_i", "DROP TRIGGER IF EXISTS ${side}_d", "DROP TRIGGER IF EXISTS ${side}_u",
        "DROP TABLE IF EXISTS $side", "DROP TABLE IF EXISTS ${SqliteSql.vectorQueue(side)}",
    ).map { DdlStatement.Text(statement(it)) }

    /** The table of each full-text index's statistics: its label's count of nodes and their texts' summed length. */
    val fullTextStats = "${name}_ft_stats"

    /**
     * What makes the full-text index [spec] as the FTS5 side table [side] (drivine-cypher-spec#834), each statement safe to
     * run again:
     * - [side], `fts5(w)` over each node's words ([SqliteFunctions.FTS_WORDS]), `rowid` its `nid`. It holds no copy of the
     *   text (`content = ''`), so a node's row is deleted by its `rowid` (`contentless_delete`, SQLite 3.43). It keeps each
     *   word's places (`detail = full`), so `<side>_v` (`fts5vocab`, `instance`) gives each word's count in each node, which
     *   a search scores by, as it scores the text's own count. Prefixes of 1 to 3 characters of a word's hex are indexed.
     * - `<side>_q` ([SqliteSql.fullTextQueue]), the nodes whose text may have changed and is not written into [side] yet.
     * - A row of [fullTextStats]: the label's count of nodes and their texts' summed length, in characters, as a search
     *   measures them ([SqliteSql.joinedText]).
     * - Triggers on the node table that keep the queue and the statistics as a node is made, changed or deleted, of SQL
     *   alone, so a plain `sqlite3` still writes the store, one of SQLite 3.43 or later built with FTS5, as the triggers
     *   delete from the side table; its writes are queued, and caught up before the next search
     *   ([SqliteSql.fullTextCatchUp]).
     * Every node of the label the side table doesn't hold is queued, and the queue caught up, and the statistics are counted
     * again: so an ensure that makes the index again over what an earlier one left, its side table dropped by hand or a
     * trigger, leaves it whole, as one made anew: where any of its triggers was gone, the side table is emptied first
     * ([triggersMissing]), so the rows of nodes written meanwhile are written again too.
     */
    private fun fullText(spec: FullTextIndexSpec, side: String): List<String> {
        val dirty = SqliteSql.fullTextQueue(side)
        fun labelled(row: String) = SqliteSql.holdsLabel("$row.labels", spec.label)
        fun length(row: String) = "length(${SqliteSql.joinedText(row, spec.keys)})"
        fun counted(row: String, sign: String) =
            "UPDATE $fullTextStats SET n = n $sign 1, total_len = total_len $sign ${length(row)} WHERE object_name = ${literal(side)} AND ${labelled(row)};"
        val made = listOf(
            "CREATE VIRTUAL TABLE IF NOT EXISTS $side USING fts5(w, tokenize = 'ascii', detail = full, content = '', contentless_delete = 1, prefix = '2 4 6')",
            "CREATE VIRTUAL TABLE IF NOT EXISTS ${side}_v USING fts5vocab($side, 'instance')",
            fullTextStatsTable,
            "CREATE TABLE IF NOT EXISTS $dirty (nid INTEGER PRIMARY KEY)",
            "INSERT INTO $side ($side) SELECT 'delete-all' WHERE ${triggersMissing(side)}",
            "INSERT OR IGNORE INTO $dirty (nid) SELECT c.nid FROM $nodes c WHERE ${labelled("c")} " +
                "AND NOT EXISTS (SELECT 1 FROM $side WHERE rowid = c.nid)",
            "INSERT INTO $fullTextStats (object_name, n, total_len) SELECT ${literal(side)}, COUNT(*), COALESCE(SUM(${length("c")}), 0) " +
                "FROM $nodes c WHERE ${labelled("c")} ON CONFLICT (object_name) DO UPDATE SET n = excluded.n, total_len = excluded.total_len",
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_i AFTER INSERT ON $nodes WHEN ${labelled("new")} BEGIN
                    INSERT OR IGNORE INTO $dirty (nid) VALUES (new.nid);
                    ${counted("new", "+")}
                END
            """,
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_d AFTER DELETE ON $nodes WHEN ${labelled("old")} BEGIN
                    DELETE FROM $side WHERE rowid = old.nid;
                    DELETE FROM $dirty WHERE nid = old.nid;
                    ${counted("old", "-")}
                END
            """,
            """
                CREATE TRIGGER IF NOT EXISTS ${side}_u AFTER UPDATE OF labels, props ON $nodes WHEN ${labelled("old")} OR ${labelled("new")} BEGIN
                    DELETE FROM $side WHERE rowid = old.nid;
                    ${counted("old", "-")}
                    ${counted("new", "+")}
                    INSERT OR IGNORE INTO $dirty (nid) SELECT new.nid WHERE ${labelled("new")};
                    DELETE FROM $dirty WHERE nid = old.nid AND NOT ${labelled("new")};
                END
            """,
        )
        return made + SqliteSql.fullTextCatchUp(nodes, side, spec.label, spec.keys)
    }

    /**
     * What drops the full-text index whose side table is [side]: its triggers, its tables and its statistics row. The
     * statistics table is made first where it isn't there, so that an index of form 2, a record alone on a store this
     * version has made no FTS5 table on, is dropped as one of form 3 is.
     */
    private fun fullTextDropped(side: String): List<DdlStatement> = listOf(
        "DROP TRIGGER IF EXISTS ${side}_i", "DROP TRIGGER IF EXISTS ${side}_d", "DROP TRIGGER IF EXISTS ${side}_u",
        "DROP TABLE IF EXISTS ${side}_v", "DROP TABLE IF EXISTS $side", "DROP TABLE IF EXISTS ${SqliteSql.fullTextQueue(side)}",
        fullTextStatsTable, "DELETE FROM $fullTextStats WHERE object_name = ${literal(side)}",
    ).map { DdlStatement.Text(statement(it)) }

    /** What makes [fullTextStats] where it isn't there. */
    private val fullTextStatsTable get() =
        "CREATE TABLE IF NOT EXISTS $fullTextStats (object_name TEXT PRIMARY KEY, n INTEGER NOT NULL, total_len INTEGER NOT NULL)"

    override fun createConstraint(spec: ConstraintSpec): List<DdlStatement> = when (spec) {
        is UniquenessConstraintSpec -> {
            val name = objectName(UNIQUE, listOf(spec.label) + spec.properties)
            statements("CREATE UNIQUE INDEX IF NOT EXISTS $name ON ${over(spec.label, spec.keys)}", recorded(spec, name))
        }
    }

    override fun dropConstraint(item: CatalogItem): List<DdlStatement> = forgotten(item)

    /**
     * The unique index built under [temporaryName] while the old one stands. SQLite renames no index, so the old one is
     * then dropped, the index made again under its name, which the data, held unique by the one just built, can't refuse,
     * and the one built first dropped.
     */
    override fun recreation(spec: ConstraintSpec): UniqueRecreation = when (spec) {
        is UniquenessConstraintSpec -> {
            val name = objectName(UNIQUE, listOf(spec.label) + spec.properties)
            val temporary = temporaryName(name)
            val over = over(spec.label, spec.keys)
            UniqueRecreation(
                name = name,
                temporary = temporary,
                leftover = listOf(DdlStatement.Text(droppedIndex(temporary))),
                build = listOf(DdlStatement.Text("CREATE UNIQUE INDEX $temporary ON $over")),
                swap = listOf(droppedIndex(name), "CREATE UNIQUE INDEX $name ON $over", droppedIndex(temporary)).map { DdlStatement.Text(it) },
                finish = listOf("CREATE UNIQUE INDEX $name ON $over", droppedIndex(temporary)).map { DdlStatement.Text(it) },
                remade = remade(CatalogItem(spec.kind, spec.label, spec.properties, spec.effectiveName), name),
            )
        }
    }

    override fun remade(item: CatalogItem, objectName: String): String =
        statement("UPDATE $catalog SET name = ${item.name?.let(::literal) ?: "name"}, object_name = ${literal(objectName)}, details = json_set(details, '$.$FORM', ${currentForm(item.kind)}) WHERE ${recordOf(item)}")

    /**
     * Whether any of the triggers that keep the side table [side] in step with the nodes is gone: then rows of nodes
     * written while it was have gone stale, and the create empties the table, so every node of the label is queued and
     * derived again, as a table made anew (liberation-data/drivine-cypher-spec#989). An index whose triggers are all
     * there, and one made the first time, are left as they are: what is stored is the same, so this is no new form.
     */
    private fun triggersMissing(side: String): String =
        "(SELECT count(*) FROM sqlite_master WHERE type = 'trigger' AND name IN (${listOf("_i", "_d", "_u").joinToString { literal(side + it) }})) < 3"

    /**
     * Whether the object a record names is there: its index, or for a full-text or a vector index ([made]'s [parts]) every
     * object its create makes, the side table, its queue, its triggers, and a full-text index's vocabulary and
     * [fullTextStats], so an ensure makes again an index one of whose objects was dropped by hand, as it would leave writes
     * failing or the side table behind the nodes written after (liberation-data/drivine-cypher-spec#989).
     */
    private fun present(objectType: String, parts: List<String>): String =
        if (parts.isEmpty()) "EXISTS (SELECT 1 FROM sqlite_master WHERE type = $objectType AND name = c.object_name)"
        else "(SELECT count(*) FROM sqlite_master WHERE name IN (c.object_name, ${parts.joinToString()})) = ${parts.size + 1}"

    /**
     * What is recorded of [kinds], and still there: an index dropped by hand is not listed, so that it is made again when
     * asked for. After the records, where [objects] names any, a row for each object of `sqlite_master` under a name
     * Drivine gives an object of [objects], recorded or not: its `type`, its `table`, the statement that made it (`sql`),
     * and of an index whether it is `unique` (`pragma_index_list`), which `store.schema` reads to tell another item under
     * the name ([org.drivine.cypher.store.schema.ItemForm]).
     */
    private fun listed(kinds: String, objects: List<String>, objectType: String = "'index'", parts: List<String> = emptyList()): String = if (objects.isEmpty()) """
        $JSON_ROWS
        SELECT json_object('kind', kind, 'label', label, 'properties', json(properties), 'name', name, 'details', json(details))
        FROM $catalog c
        WHERE kind IN ($kinds)
          AND (object_name IS NULL OR ${present(objectType, parts)})
        ORDER BY label, properties
    """.trimIndent() else """
        $JSON_ROWS
        SELECT listed FROM (
            SELECT 0 AS part, label, properties, json_object('kind', kind, 'label', label, 'properties', json(properties), 'name', name, 'details', json(details)) AS listed
            FROM $catalog c
            WHERE kind IN ($kinds)
              AND (object_name IS NULL OR ${present(objectType, parts)})
            UNION ALL
            SELECT 1, m.name, NULL,
                   json_object('object', m.name, 'type', m.type, 'table', m.tbl_name, 'sql', m.sql,
                               'unique', (SELECT l."unique" FROM pragma_index_list(m.tbl_name) l WHERE l.name = m.name))
            FROM sqlite_master m
            WHERE ${namedAs("m.name", objects, upper = false)}
        )
        ORDER BY part, label, properties
    """.trimIndent()

    // A full-text and a vector index's record names its side table, a table; every other record's object is an index (#834).
    override fun listIndexesQuery(kind: SchemaItemKind): String = listed(
        literal(kind.name), if (kind == SchemaItemKind.RANGE_INDEX) listOf(RANGE) else emptyList(),
        if (kind == SchemaItemKind.FULLTEXT_INDEX || kind == SchemaItemKind.VECTOR_INDEX) "'table'" else "'index'",
        made(kind),
    )

    /**
     * Whether every object the create of the full-text or vector index whose record is `c` makes is there ([present]):
     * what an ensure's listing and a search's lookup ask alike, so a search reads no side table an ensure would make
     * again, as one whose trigger was dropped would be behind the nodes (liberation-data/drivine-cypher-spec#987, #989).
     */
    fun everyObjectMade(kind: SchemaItemKind): String = present("'table'", made(kind))

    /** The names of what a full-text or a vector index's create makes beside its side table, `c.object_name`: see [present]. */
    private fun made(kind: SchemaItemKind): List<String> = when (kind) {
        SchemaItemKind.VECTOR_INDEX -> listOf("_q", "_i", "_d", "_u").map { "c.object_name || ${literal(it)}" }
        SchemaItemKind.FULLTEXT_INDEX -> listOf("_q", "_v", "_i", "_d", "_u").map { "c.object_name || ${literal(it)}" } + literal(fullTextStats)
        else -> emptyList()
    }

    override fun listConstraintsQuery(): String = listed(literal(SchemaItemKind.UNIQUENESS_CONSTRAINT.name), listOf(UNIQUE))

    companion object {
        /** The store's name, for what is said of a graph name it cannot take. */
        const val ENGINE = "SQLite"

        /** SQLite takes a name of any length; this keeps one as long as the other stores' do. */
        const val MAX_OBJECT_NAME = 63

        /**
         * The form a full-text index is made in: form 3, an FTS5 side table and what keeps it (drivine-cypher-spec#834).
         * One made in form 2 was a record alone, and a search read every node of its label; it is kept, and searched so,
         * until it is made again.
         */
        const val FULL_TEXT_FORM = 3

        /** The form a SQLite vector index is made in: a side table of packed embeddings (drivine-cypher-spec#834); 2 was its record alone. */
        const val VECTOR_FORM = 3

        /** What [made] gives for a store whose tables give a deleted row's id again. */
        const val REUSES_IDS = -1

        /** The file of the database a connection is on: an empty text for an in-memory or temporary one. */
        const val FILE = "SELECT file FROM pragma_database_list WHERE name = 'main'"

        /**
         * What a statement whose text values are JSON opens with: SQLite has no JSON type for a column to say so, so a
         * library reads a column of such a statement as JSON by it.
         */
        const val JSON_ROWS = "/* drivine:json */"

        /** What the name of a range index, and of a uniqueness constraint's index, says it is. */
        const val RANGE = "ix"
        const val UNIQUE = "uq"

        /** Why [name] cannot name a graph here; null where it can (see [SqlStoreDdl.refusal]). */
        fun refusal(name: String): String? = SqlStoreDdl.refusal(name, ENGINE, MAX_OBJECT_NAME)
    }
}
