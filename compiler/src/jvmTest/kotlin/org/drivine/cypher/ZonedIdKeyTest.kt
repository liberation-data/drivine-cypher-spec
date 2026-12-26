package org.drivine.cypher

import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.IdSql
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.Temporal
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A write plan keys an id that is a moment in a time zone by name with its zone, on SQLite, so two ids at one instant and
 * offset in two zones, which Neo4j keeps apart, key apart, and the key a library works out of the id's value is the one the
 * store reads back (liberation-data/drivine-cypher-spec#255).
 */
class ZonedIdKeyTest {
    @Test
    fun `two moments at one instant and offset in two zones key apart, and the value's key is the store's`() {
        val ids = listOf("2020-06-01T12:00+02:00[Europe/Stockholm]", "2020-06-01T12:00+02:00[Europe/Berlin]", "2020-06-01T12:00+02:00")
        SqliteStore().use { store ->
            val written = ids.map { StoreValues.text(TemporalValue(Temporal.DATE_TIME, it), Store.SQLITE) }
            written.forEachIndexed { i, json -> store.execute("INSERT INTO g_node (nid, labels, props) VALUES (${i + 1}, '[\"Z\"]', json_object('id', json('${json.replace("'", "''")}')))") }
            val read = store.sql("SELECT ${IdSql.planKey(Store.SQLITE, "c", "id")} FROM g_node c ORDER BY c.nid").map { it.single() }
            assertEquals(written.map { IdSql.planKeyOf(Store.SQLITE, it) }, read)
            assertEquals(3, read.toSet().size, "$read")
        }
        // A moment in no zone keys as it always did: its text.
        assertEquals("2020-06-01T12:00:00+02:00", IdSql.planKeyOf(Store.SQLITE, CypherJson.writeValueAsString(org.drivine.cypher.store.ValueLayout.tag(Temporal.DATE_TIME, "2020-06-01T12:00:00+02:00"))))
    }

    @Test
    fun `a search reports an id in a zone by name with its zone, and one in none as it always did`() {
        SqliteStore().use { store ->
            listOf("2020-06-01T12:00+02:00[Europe/Stockholm]", "2020-06-01T12:00+02:00").forEachIndexed { i, id ->
                val json = StoreValues.text(TemporalValue(Temporal.DATE_TIME, id), Store.SQLITE).replace("'", "''")
                store.execute("INSERT INTO g_node (nid, labels, props) VALUES (${i + 1}, '[\"Z\"]', json_object('id', json('$json')))")
            }
            val read = store.sql("SELECT ${IdSql.zonedKeyText("c", "id")} FROM g_node c ORDER BY c.nid").map { it.single() }
            assertEquals(listOf("2020-06-01T12:00:00+02:00[Europe/Stockholm]", "2020-06-01T12:00:00+02:00"), read)
        }
    }
}
