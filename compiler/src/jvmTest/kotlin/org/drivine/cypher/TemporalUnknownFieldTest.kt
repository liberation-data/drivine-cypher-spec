package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#641: a temporal value's field by a name no temporal value has a field of, `.foo`, gave
 * null on the SQL stores, where Neo4j fails the statement, "No such field: foo". Where the statement makes the value of its
 * kind, it is refused as the statement compiles, as #617 refuses a field the kind has none of. Where only the row tells the
 * kind, as of a stored property, a statement that writes fails as it runs, and one that only reads gives null (#453). Neo4j
 * reads a field's name whatever the case of its letters, `d.Year` as `d.year`, and a name of no temporal field of a map or a
 * node is null, as before. refusals.yaml and temporal.yaml pin these on each store; this runs them on SQLite in memory.
 */
class TemporalUnknownFieldTest {
    private val compilers = listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"), SqliteCypherCompiler("g", null))

    @Test
    fun `a name no temporal value has a field of is refused where the statement makes the value of its kind, on each store`() {
        val date = mapOf("d" to java.time.LocalDate.of(2020, 1, 1))
        for ((cypher, refusal) in listOf(
            "RETURN date('2020-01-01').foo" to "A date has no field foo, as in Neo4j.",
            "RETURN time('12:31Z').foo" to "A time has no field foo, as in Neo4j.",
            "RETURN localtime('12:31').foo" to "A local time has no field foo, as in Neo4j.",
            "RETURN datetime('2020-01-01T00:00Z').foo" to "A datetime has no field foo, as in Neo4j.",
            "RETURN localdatetime('2020-01-01T00:00').foo" to "A local datetime has no field foo, as in Neo4j.",
            "RETURN duration('P1D').foo" to "A duration has no field foo, as in Neo4j.",
            "WITH date('2020-01-01') AS d RETURN d.foo" to "A date has no field foo, as in Neo4j.",
            "RETURN \$d.foo" to "A date has no field foo, as in Neo4j.",
            "UNWIND [date('2020-01-01')] AS d RETURN d.foo" to "A date has no field foo, as in Neo4j.",
            "MATCH (n) WHERE date(n.t).foo IS NULL RETURN 1" to "A date has no field foo, as in Neo4j.",
        )) for (compiler in compilers) {
            val refused = assertThrows<CompilerException>("${compiler::class.simpleName}: $cypher") { compiler.compile(cypher, date) }
            assertEquals(refusal, refused.message, "${compiler::class.simpleName}: $cypher")
        }
    }

    @Test
    fun `a field's name is read whatever its case, and a field of its kind as before`() {
        SqliteStore().use { store ->
            assertEquals("[[2020,2020,1,12]]", store.run("RETURN [date('2020-01-01').Year, date('2020-01-01').YEAR, duration('P1D').Days, time('12:31Z').hour]").replace(" ", ""))
            store.run("CREATE (:T {k: 't', t: date('2020-01-01'), d: duration('P1D'), m: 1})")
            assertEquals("[[2020,2020,1]]", store.run("MATCH (n:T) RETURN [n.t.year, n.t.Year, n.d.DAYS]").replace(" ", ""))
            assertEquals("[[1577836800,\"+01:00\",3]]", store.run("RETURN [datetime('2020-01-01T00:00Z').epochseconds, datetime('2020-01-01T00:00+01:00').TimeZone, duration('P10D').DAYSOFWEEK]").replace(" ", ""))
        }
    }

    @Test
    fun `an unwound item's field is read whatever its case, and a map's key by its case`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {k: 't', ts: [date('2020-01-01'), date('2021-01-01')]})")
            assertEquals("[2020, 2021]", store.run("MATCH (n:T) UNWIND n.ts AS d RETURN d.Year"))
            assertEquals("[[1,2,null]]", store.run("UNWIND [{Year: 1, year: 2}] AS m RETURN [m.Year, m.year, m.YEAR]").replace(" ", ""))
            assertEquals("[[5,null]]", store.run("UNWIND \$rows AS m RETURN [m.Year, m.YEAR]", mapOf("rows" to listOf(mapOf("Year" to 5)))).replace(" ", ""))
            assertEquals("[2021, 2021]", store.run("MATCH (n:T) UNWIND n.ts AS d SET n.z = d.Year RETURN n.z"))
            assertTrue(store.run("MATCH (n:T) UNWIND n.ts AS d SET n.z = d.foo").startsWith("fails: "))
        }
    }

    @Test
    fun `of a stored temporal value, a write fails as it runs, and a read gives null, as for a field of another kind (#453)`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {k: 't', t: date('2020-01-01'), tm: time('12:31Z'), d: duration('P1D'), z: 'kept'})")
            for (cypher in listOf("MATCH (n:T) SET n.z = n.t.foo", "MATCH (n:T) SET n.z = n.tm.foo", "MATCH (n:T) SET n.z = n.d.foo")) {
                assertTrue(store.run(cypher).startsWith("fails: "), cypher)
            }
            assertEquals("[\"kept\"]", store.run("MATCH (n:T) RETURN n.z"))
            assertEquals("[[null,null,null]]", store.run("MATCH (n:T) RETURN [n.t.foo, n.tm.foo, n.d.foo]").replace(" ", ""))
            // A field of its kind, by any case, is written.
            assertEquals("[[2020,1]]", store.run("MATCH (n:T) SET n.z = [n.t.Year, n.d.days] RETURN n.z").replace(" ", ""))
        }
    }

    @Test
    fun `a value that may be a map, a CASE's, a coalesce()'s or a list's item, is not refused, and reads the map's entry`() {
        val cyphers = listOf(
            "RETURN CASE WHEN false THEN date('2020-01-01') ELSE {foo: 1} END.foo",
            "MATCH (n:T) RETURN coalesce(date(n.x), {foo: 1}).foo",
            "RETURN [date('2020-01-01'), {foo: 1}][1].foo",
        )
        for (compiler in compilers) for (cypher in cyphers) compiler.compile(cypher)
        SqliteStore().use { store ->
            store.run("CREATE (:T {k: 't'})")
            for (cypher in cyphers) assertEquals("[1]", store.run(cypher), cypher)
        }
    }

    @Test
    fun `a name of no temporal field of a map or a node is null, as before`() {
        SqliteStore().use { store ->
            store.run("CREATE (:T {k: 't', m: 1})")
            assertEquals("[[null,null,null,1]]", store.run("WITH {a: 1} AS m MATCH (n:T) RETURN [m.foo, n.foo, n.Year, {Year: 1}.Year]").replace(" ", ""))
        }
        // Compiled on each store, not refused.
        for (compiler in compilers) for (cypher in listOf("WITH {a: 1} AS m RETURN m.foo", "MATCH (n) RETURN n.foo, n.t.foo", "RETURN {foo: 1}.foo")) compiler.compile(cypher)
    }
}
