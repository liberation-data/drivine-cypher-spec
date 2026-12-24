package org.drivine.cypher

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * liberation-data/drivine-cypher-spec#919: compiled `toUpper()` on SQLite calls the module's `drivine_upper`, which uppers as
 * Neo4j's `toUpper()` does, Java's `toUpperCase(Locale.ROOT)`: `ß` as `SS`, a ligature as its letters. Run on SQLite in memory
 * with the module's host functions registered, of a text given, a parameter and a property.
 */
class UpperSqliteTest {

    @Test
    fun `compiled toUpper uppers as Neo4j's does on SQLite`() = SqliteStore().use { store ->
        assertEquals(listOf("[\"STRASSE\",\"FI\",\"\u02bcN\",\"\u0399\u0308\u0301\",\"II\",null]"),
            store.rows("RETURN [toUpper('straße'), toUpper('ﬁ'), toUpper(\$p), toUpper('\u0390'), toUpper('iı'), toUpper(null)]", mapOf("p" to "ŉ")))
        store.run("CREATE (:U {name: 'Weiß'})")
        assertEquals(listOf("\"WEISS\""), store.rows("MATCH (n:U) RETURN toUpper(n.name)"))
    }
}
