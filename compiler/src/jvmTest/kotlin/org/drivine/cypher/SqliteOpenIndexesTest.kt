package org.drivine.cypher

import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ddl.DdlStatement
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.marker.SchemaMarker
import org.drivine.cypher.store.marker.SqliteMarkerStatements
import org.drivine.cypher.store.marker.SqliteStoreStampStatements
import org.drivine.cypher.store.marker.StoreStamp
import org.drivine.cypher.store.marker.StoreLayout
import org.drivine.cypher.store.migrate.MigrationStatements
import org.drivine.schema.made
import org.sqlite.SQLiteConfig
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Opening a SQLite store reads Drivine's own two nodes, the store stamp and the schema marker, through an index of each
 * label, not by a scan of every node (liberation-data/drivine-cypher-spec#936).
 */
class SqliteOpenIndexesTest {
    private val ddl = SqliteDdl(SqliteStore.GRAPH)

    /** What [statement] is planned as: SQLite's `EXPLAIN QUERY PLAN`, each step's detail, with [parameters] named. */
    private fun plan(store: SqliteStore, statement: String): List<String> =
        store.sql("EXPLAIN QUERY PLAN ${statement.replace(Regex("\\$(\\w+)"), ":$1")}").map { it.last()!! }

    @Test
    fun `the stamp's and the marker's statements each read its label's index, not every node`() {
        // Alone, and beside the stamp's and the marker's uniqueness constraints, partial indexes over the same labels, as a library makes them.
        for (constrained in listOf(false, true)) SqliteStore().use { store ->
            if (constrained) listOf(StoreStamp.CONSTRAINT, SchemaMarker.CONSTRAINT).forEach { spec ->
                ddl.createConstraint(spec.made()).forEach { store.sql((it as DdlStatement.Text).statement) }
            }
            ddl.openIndexes.forEach { store.sql(it) }
            val stamp = SqliteStoreStampStatements(ddl)
            val marker = SqliteMarkerStatements(ddl)
            val statements = mapOf(
                "readStamps" to (stamp.readStamps to StoreStamp.LABEL),
                "assignIfAbsent" to (stamp.assignIfAbsent to StoreStamp.LABEL),
                "restampLayout" to (stamp.restampLayout to StoreStamp.LABEL),
                "migration stampLayout" to (MigrationStatements.Sqlite(ddl).stampLayout to StoreStamp.LABEL),
                "marker read" to (marker.read(SchemaMarker.SCOPE_PROPERTY) to SchemaMarker.LABEL),
                "marker merge" to (marker.merge to SchemaMarker.LABEL),
                "marker deleteAllButNewest" to (marker.deleteAllButNewest to SchemaMarker.LABEL),
                "marker delete" to (marker.delete to SchemaMarker.LABEL),
                "marker scopes" to (marker.scopes to SchemaMarker.LABEL),
            )
            for ((name, pair) in statements) {
                val (statement, label) = pair
                val steps = plan(store, statement)
                val index = if (label == StoreStamp.LABEL) "${SqliteStore.GRAPH}_node_store" else "${SqliteStore.GRAPH}_node_marker"
                assertTrue(steps.any { "USING INDEX $index" in it || "USING COVERING INDEX $index" in it }, "$name reads $index (constrained: $constrained): $steps")
                assertTrue(steps.none { it.matches(Regex("SCAN (n|m|${ddl.nodes})( .*)?")) && "INDEX" !in it }, "$name scans every node (constrained: $constrained): $steps")
            }
        }
    }

    @Test
    fun `a store made before them opens on a connection that may only read it, as before, and a writer then makes them`() {
        val file = File.createTempFile("drivine-936", ".db").also { it.delete(); it.deleteOnExit() }
        // A store as a version before #936 made it: the ddl alone, a stamp and a marker.
        SqliteStore(url = "jdbc:sqlite:${file.path}").use { store ->
            store.execute("""INSERT INTO ${ddl.nodes} (labels, props) VALUES ('["${StoreStamp.LABEL}"]', '{"key":"k","storeId":"s","assignedAt":"1","layout":2}')""")
            store.execute("""INSERT INTO ${ddl.nodes} (labels, props) VALUES ('["${SchemaMarker.LABEL}"]', '{"scope":"x"}')""")
        }
        val readOnly = SQLiteConfig().apply { setReadOnly(true) }.toProperties()
        DriverManager.getConnection("jdbc:sqlite:${file.path}", readOnly).use { c ->
            fun count(sql: String) = c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } }
            // The store is made, as before: the indexes aren't counted.
            assertEquals(ddl.ddl.size, count(ddl.made))
            assertEquals(0, count(ddl.indexesMade))
            // A library tries them, and SQLite refuses the write: it carries on with the store as it is.
            val refused = assertFailsWith<SQLException> { c.createStatement().use { it.execute(ddl.openIndexes.first()) } }
            assertTrue("READONLY" in refused.message!!.uppercase(), refused.message)
            assertEquals(1, c.createStatement().use { s -> s.executeQuery(SqliteStoreStampStatements(ddl).readStamps).use { var n = 0; while (it.next()) n++; n } })
        }
        // A connection with `query_only` set is refused them alike, and reads the stamp without them.
        DriverManager.getConnection("jdbc:sqlite:${file.path}").use { c ->
            c.createStatement().use { it.execute("PRAGMA query_only = 1") }
            assertEquals(0, c.createStatement().use { s -> s.executeQuery(ddl.indexesMade).use { it.next(); it.getInt(1) } })
            val refused = assertFailsWith<SQLException> { c.createStatement().use { it.execute(ddl.openIndexes.first()) } }
            assertTrue("READONLY" in refused.message!!.uppercase(), refused.message)
            assertEquals(1, c.createStatement().use { s -> s.executeQuery(SqliteStoreStampStatements(ddl).readStamps).use { var n = 0; while (it.next()) n++; n } })
        }
        // A writer makes them, once.
        SqliteStore(url = "jdbc:sqlite:${file.path}").use { store ->
            assertEquals(listOf(listOf("0")), store.sql(ddl.indexesMade))
            ddl.openIndexes.forEach { store.sql(it) }
            assertEquals(listOf(listOf("${ddl.openIndexes.size}")), store.sql(ddl.indexesMade))
            ddl.openIndexes.forEach { store.sql(it) }
            assertEquals(listOf(listOf("${ddl.openIndexes.size}")), store.sql(ddl.indexesMade))
        }
        // And a reader that may only read it finds them made, so it runs nothing.
        DriverManager.getConnection("jdbc:sqlite:${file.path}", readOnly).use { c ->
            assertEquals(ddl.openIndexes.size, c.createStatement().use { s -> s.executeQuery(ddl.indexesMade).use { it.next(); it.getInt(1) } })
        }
    }

    @Test
    fun `the layout check takes the indexes for no layout's objects, so a store that has them is judged as one that hasn't`() {
        SqliteStore().use { store ->
            val before = store.sql(SqliteStoreStampStatements(ddl).layoutObjects.substringAfter("\n")).map { it.single()!! }
            ddl.openIndexes.forEach { store.sql(it) }
            val after = store.sql(SqliteStoreStampStatements(ddl).layoutObjects.substringAfter("\n")).map { it.single()!! }
            assertTrue(after.size == before.size + 2, "the listing holds them: $after")
            val parse = { rows: List<String> -> rows.map { CypherJsonish.map(it) } }
            for (stamps in listOf(emptyList(), listOf(mapOf<String, Any?>("layout" to 2)))) {
                assertEquals(
                    StoreLayout.verdict("SQLITE", "g", stamps, false, parse(before), ddl),
                    StoreLayout.verdict("SQLITE", "g", stamps, false, parse(after), ddl),
                    "stamps $stamps",
                )
            }
            assertEquals(emptyList(), StoreLayout.oldObjects(ddl, parse(after)))
            assertEquals(StoreLayout.ownObjects(ddl, parse(before)), StoreLayout.ownObjects(ddl, parse(after)))
        }
    }

    @Test
    fun `their names are no other graph's in the same file, so two graphs whose names differ by a suffix both open`() {
        // Graph `g`'s indexes begin `g_node_`, as graph `g_node`'s base objects do: none may share a name, which SQLite refuses.
        val other = SqliteDdl("${SqliteStore.GRAPH}_node")
        for (otherFirst in listOf(false, true)) SqliteStore().use { store ->
            val steps = if (otherFirst) listOf(other.ddl + other.openIndexes, ddl.openIndexes) else listOf(ddl.openIndexes, other.ddl + other.openIndexes)
            steps.forEach { statements -> statements.forEach { store.execute(it) } }
            for (graph in listOf(ddl, other)) {
                assertEquals(listOf(listOf("${graph.ddl.size}")), store.sql(graph.made), "${graph.name} made (its fellow first: $otherFirst)")
                assertEquals(listOf(listOf("${graph.openIndexes.size}")), store.sql(graph.indexesMade), "${graph.name} indexes (its fellow first: $otherFirst)")
            }
        }
    }

    /** A listing row, `{name, type}` as JSON text, as a map. */
    private object CypherJsonish {
        private val mapper = com.fasterxml.jackson.databind.ObjectMapper()
        @Suppress("UNCHECKED_CAST")
        fun map(json: String): Map<String, Any?> = mapper.readValue(json, Map::class.java) as Map<String, Any?>
    }
}
