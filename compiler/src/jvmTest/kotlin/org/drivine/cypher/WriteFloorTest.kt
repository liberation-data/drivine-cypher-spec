package org.drivine.cypher

import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.marker.LayoutGate
import org.drivine.cypher.store.marker.MarkerStatements
import org.drivine.cypher.store.marker.SchemaMarker
import java.io.File
import java.sql.DriverManager
import java.sql.SQLException
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.assertThrows

/**
 * A store that may hold a moment in a time zone by name refuses an earlier client's updates, which would write such a moment
 * back with its zone lost, and keeps its reads (liberation-data/drivine-cypher-spec#255): a statement that writes and may make
 * one raises the store's floor first ([org.drivine.cypher.sql.CompiledCypher.raisesFloor]), and SQLite's floor is a trigger
 * that calls a function only a client of the write level registers.
 */
class WriteFloorTest {
    private val sqlite = SqliteCypherCompiler(SqliteStore.GRAPH)

    @Test
    fun `a statement that writes and may make a moment in a zone by name raises the floor, and no other does`() {
        val stockholm = ZonedDateTime.of(2020, 6, 1, 12, 0, 0, 0, ZoneId.of("Europe/Stockholm"))
        val raising = listOf(
            "CREATE (n:Z {d: datetime('2020-06-01T12:00[Europe/Stockholm]')})" to emptyMap(),
            "CREATE (n:Z {d: datetime({year: 2020, month: 6, day: 1, timezone: 'Europe/Stockholm'})})" to emptyMap(),
            "CREATE (n:Z {d: \$d})" to mapOf("d" to stockholm),
            "CREATE (n:Z {d: [\$d]})" to mapOf("d" to stockholm),
            // A text read as a moment as the statement runs may be one in a zone: conservative.
            "CREATE (n:Z {d: datetime(\$s)})" to mapOf("s" to "2020-06-01T12:00+02:00"),
            "MATCH (m:Z) SET m.d = datetime(m.s)" to emptyMap(),
        )
        raising.forEach { (cypher, parameters) -> assertEquals(LayoutGate.WRITES, sqlite.compile(cypher, parameters).raisesFloor, cypher) }
        val not = listOf(
            "CREATE (n:Z {d: datetime('2020-06-01T12:00+02:00')})" to emptyMap(),
            "CREATE (n:Z {d: datetime('2020-06-01T12:00+02:00') + duration('P1D')})" to emptyMap(),
            "RETURN datetime('2020-06-01T12:00[Europe/Stockholm]')" to emptyMap(),
            "MATCH (n:Z) RETURN datetime(n.s)" to emptyMap(),
            "CREATE (n:Z {d: \$d})" to mapOf("d" to stockholm.toOffsetDateTime()),
        )
        not.forEach { (cypher, parameters) -> assertEquals(null, sqlite.compile(cypher, parameters).raisesFloor, cypher) }
        // A store that holds no zone raises none.
        assertEquals(null, PostgresCypherCompiler("g").compile("CREATE (n:Z {d: datetime('2020-06-01T12:00+02:00')})").raisesFloor)
    }

    @Test
    fun `a raised floor refuses a client without the write level its updates, keeps its reads, inserts and deletes, and lets this one write`() {
        val file = File.createTempFile("drivine-floor", ".db").also { it.delete(); it.deleteOnExit() }
        val ddl = SqliteDdl(SqliteStore.GRAPH)
        SqliteStore(url = "jdbc:sqlite:${file.path}").use { store ->
            store.execute("INSERT INTO ${ddl.nodes} (labels, props) VALUES ('[\"Z\"]', '{}')")
            // An earlier client writes as it did before the floor is raised.
            DriverManager.getConnection("jdbc:sqlite:${file.path}").use { old -> old.createStatement().use { it.execute("INSERT INTO ${ddl.nodes} (labels, props) VALUES ('[\"Z\"]', '{}')") } }
            ddl.raiseFloor.forEach { store.sql(it) }
            ddl.raiseFloor.forEach { store.sql(it) }
            assertEquals(listOf(listOf("${LayoutGate.WRITES}")), store.sql("SELECT writes FROM ${ddl.floor}"))
            assertEquals("[\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"]", store.run("CREATE (n:Z {d: datetime('2020-06-01T12:00[Europe/Stockholm]')}) RETURN toString(n.d)"))
        }
        DriverManager.getConnection("jdbc:sqlite:${file.path}").use { old ->
            // An update, which would write a zoned moment back with its zone lost, is refused.
            for (write in listOf("UPDATE ${ddl.nodes} SET props = '{}'", "UPDATE ${ddl.edges} SET props = '{}'")) {
                val refused = assertThrows<SQLException>(write) { old.createStatement().use { it.execute(write) } }
                assertTrue(LayoutGate.SQLITE_FLOOR_REFUSAL in refused.message!!, "$write: ${refused.message}")
            }
            // An insert that updates on a conflict is an update, refused as it is prepared, whether or not it would update: the
            // schema marker's merge. The marker's read goes on.
            val marker = MarkerStatements.of(ddl)
            val merge = assertThrows<SQLException> { old.prepareStatement(marker.merge).close() }
            assertTrue(LayoutGate.SQLITE_FLOOR_REFUSAL in merge.message!!, merge.message)
            old.prepareStatement(marker.read(SchemaMarker.ITEMS)).use { s -> s.setString(1, "s"); s.executeQuery().use { assertTrue(!it.next()) } }
            // Its reads go on, and its inserts and deletes, which lose no zone: drivine4j's stamp of the store as it opens one,
            // an insert that inserts nothing, among them.
            assertEquals(3, old.createStatement().use { s -> s.executeQuery("SELECT count(*) FROM ${ddl.nodes}").use { it.next(); it.getInt(1) } })
            old.createStatement().use { it.execute("INSERT INTO ${ddl.nodes} (labels, props) SELECT '[\"Z\"]', '{}' WHERE NOT EXISTS (SELECT 1 FROM ${ddl.nodes})") }
            old.createStatement().use { it.execute("INSERT INTO ${ddl.nodes} (labels, props) VALUES ('[\"Y\"]', '{}')") }
            old.createStatement().use { it.execute("DELETE FROM ${ddl.nodes} WHERE labels = '[\"Y\"]'") }
        }
        assertEquals(mapOf(LayoutGate.Refusal.VERSION.word to mapOf("message" to LayoutGate.SQLITE_FLOOR_REFUSAL)), LayoutGate.refusals(ddl))
    }

    @Test
    fun `a library's save of a moment in a zone by name raises the floor on SQLite, and is refused where the store holds none`() {
        val stockholm = ZonedDateTime.of(2020, 6, 1, 12, 0, 0, 0, ZoneId.of("Europe/Stockholm"))
        assertEquals(LayoutGate.WRITES, org.drivine.cypher.store.StoreValues.raisesFloor(mapOf("at" to listOf(stockholm)), org.drivine.cypher.api.Store.SQLITE))
        assertEquals(null, org.drivine.cypher.store.StoreValues.raisesFloor(stockholm.toOffsetDateTime(), org.drivine.cypher.api.Store.SQLITE))
        for (store in listOf(org.drivine.cypher.api.Store.POSTGRES, org.drivine.cypher.api.Store.ORACLE)) {
            assertEquals(null, org.drivine.cypher.store.StoreValues.raisesFloor(stockholm, store))
            assertEquals("The time zone 'Europe/Stockholm' is Cypher, and is not compiled to SQL yet.", org.drivine.cypher.store.StoreValues.refusal(mapOf("at" to stockholm), store), store.id)
        }
        // The JSON request a library's save plan writes by.
        val zoned = "{\"\$temporal\": \"DATE_TIME\", \"text\": \"2020-06-01T12:00+02:00[Europe/Stockholm]\"}"
        val sqlite = org.drivine.cypher.api.CompileJson.compile("{\"write\": $zoned, \"store\": \"sqlite\"}")
        assertTrue("\"raisesFloor\":1" in sqlite && "\"z\":\"Europe/Stockholm\"" in sqlite, sqlite)
        assertTrue("raisesFloor" !in org.drivine.cypher.api.CompileJson.compile("{\"write\": {\"\$temporal\": \"DATE_TIME\", \"text\": \"2020-06-01T12:00+02:00\"}, \"store\": \"sqlite\"}"))
        assertTrue("The time zone 'Europe/Stockholm'" in org.drivine.cypher.api.CompileJson.compile("{\"write\": $zoned, \"store\": \"postgres\"}"))
    }
}
