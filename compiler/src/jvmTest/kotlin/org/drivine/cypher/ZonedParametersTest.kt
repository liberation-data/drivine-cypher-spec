package org.drivine.cypher

import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.Temporal
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.assertThrows

/**
 * A moment in a time zone by name given as a parameter keeps its zone where the store holds one, SQLite, and is refused where it
 * doesn't yet, Postgres and Oracle, rather than kept at its offset with its zone lost (liberation-data/drivine-cypher-spec#255).
 */
class ZonedParametersTest {
    private val stockholm = ZonedDateTime.of(2020, 6, 1, 12, 0, 0, 0, ZoneId.of("Europe/Stockholm"))
    private val given = listOf(
        stockholm,
        TemporalValue(Temporal.DATE_TIME, "2020-06-01T12:00+02:00[Europe/Stockholm]"),
        mapOf("at" to listOf(stockholm)),
    )

    @Test
    fun `SQLite keeps a zone given, stored and read back`() {
        SqliteStore().use { store ->
            given.take(2).forEach { d ->
                assertEquals("[\"2020-06-01T12:00:00+02:00[Europe/Stockholm]\"]", store.run("CREATE (n:Z {d: \$d}) RETURN toString(n.d)", mapOf("d" to d)), "$d")
            }
            assertEquals("[\"Europe/Stockholm\"]", store.run("RETURN \$d.timezone", mapOf("d" to stockholm)))
            // A moment at an offset alone is given as it always was.
            assertEquals("[\"2020-06-01T12:00:00+02:00\"]", store.run("RETURN toString(\$d)", mapOf("d" to stockholm.toOffsetDateTime().toZonedDateTime())))
        }
    }

    @Test
    fun `Postgres and Oracle refuse a zone given, at any depth`() {
        listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g")).forEach { compiler ->
            given.forEach { d ->
                assertEquals(
                    "The time zone 'Europe/Stockholm' is Cypher, and is not compiled to SQL yet.",
                    assertThrows<CompilerException> { compiler.compile("RETURN \$d", mapOf("d" to d)) }.message,
                    "${compiler::class.simpleName}: $d",
                )
            }
            compiler.compile("RETURN \$d", mapOf("d" to stockholm.toOffsetDateTime()))
        }
    }

    @Test
    fun `a value written for Postgres or Oracle refuses a zone as a statement does, and SQLite's keeps it`() {
        // A host's write of a value as the store holds it, as a save writes one: Postgres and Oracle each wrote the zone as a `z` neither
        // reads, so it was read back at its offset alone, though keyed with its zone.
        fun write(store: String, value: Any?) = org.drivine.cypher.store.StoreValues.text(value, org.drivine.cypher.api.Store.of(store)!!)
        listOf("postgres", "oracle").forEach { store ->
            given.forEach { d ->
                assertEquals(
                    "The time zone 'Europe/Stockholm' is Cypher, and is not compiled to SQL yet.",
                    assertThrows<CompilerException> { write(store, d) }.message,
                    "$store: $d",
                )
            }
            assertEquals(false, "\"z\"" in write(store, stockholm.toOffsetDateTime()), store)
        }
        assertEquals(true, "\"z\":\"Europe/Stockholm\"" in write("sqlite", stockholm), write("sqlite", stockholm))
    }
}
