package org.drivine.cypher

import org.drivine.cypher.api.CompileJson
import org.drivine.cypher.api.CypherCompiler
import org.drivine.cypher.api.GraphOptions
import org.drivine.cypher.api.IndexKind
import org.drivine.cypher.api.Store
import org.drivine.cypher.json.CypherJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#306: on Oracle, a lookup by an indexed property compares the expressions of the index the
 * store has, a uniqueness constraint's where it has one, else a range index's, and of no other: Oracle evaluated the other's as
 * a filter on each row the index gave. Where the kind isn't given, both, as before. The equality of the property is always
 * written beside them, so no comparison left out can keep a node that isn't equal.
 */
class OracleIndexKindTest {

    private val lookup = "MATCH (p:Person {born: \$b}) RETURN p.name"

    private fun sql(kinds: Set<Triple<String, String, IndexKind>>, indexed: Set<Pair<String, String>> = setOf("Person" to "born")): String =
        (CypherCompiler.compile(Store.ORACLE, GraphOptions("g", indexedProperties = indexed, indexKinds = kinds), lookup, mapOf("b" to 1907)) as org.drivine.cypher.api.Compiled).sql

    /** Whether [sql] compares a uniqueness constraint's expressions (its label and the property both tested) and a range index's. */
    private fun pairs(sql: String): Pair<Boolean, Boolean> {
        val unique = Regex("""CASE WHEN JSON_EXISTS\(n1\.labels, '\$\[\*\]\?\(@ == "Person"\)'\) AND JSON_EXISTS\(n1\.props, '\$\.born'\) THEN""").findAll(sql).count()
        val range = Regex("""CASE WHEN JSON_EXISTS\(n1\.labels, '\$\[\*\]\?\(@ == "Person"\)'\) THEN""").findAll(sql).count()
        return (unique > 0) to (range > 0)
    }

    /** The equality of the property itself, which every form writes. */
    private val equality = "JSON_VALUE(n1.props, '\$.born' RETURNING NUMBER NULL ON ERROR TYPE(STRICT)) = TO_NUMBER("

    @Test
    fun `a range index's expressions alone where the store has a range index, and a uniqueness constraint's where it has one`() {
        val range = sql(setOf(Triple("Person", "born", IndexKind.RANGE)))
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(range), range)
        val unique = sql(setOf(Triple("Person", "born", IndexKind.UNIQUE)))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(unique), unique)
        listOf(range, unique).forEach { assertTrue(equality in it, it) }
    }

    @Test
    fun `a property with both a range index and a uniqueness constraint compares the constraint's, which Oracle reads through`() {
        val both = sql(setOf(Triple("Person", "born", IndexKind.RANGE), Triple("Person", "born", IndexKind.UNIQUE)))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(both), both)
        assertTrue(equality in both, both)
    }

    @Test
    fun `with no kind given both are compared, as before, and the SQL is shorter with one`() {
        val unknown = sql(emptySet())
        assertEquals<Pair<Boolean, Boolean>>(true to true, pairs(unknown), unknown)
        // A kind for another label or property changes nothing here.
        assertEquals(unknown, sql(setOf(Triple("Movie", "born", IndexKind.RANGE), Triple("Person", "name", IndexKind.UNIQUE))))
        assertTrue(sql(setOf(Triple("Person", "born", IndexKind.RANGE))).length < unknown.length * 2 / 3)
    }

    @Test
    fun `a property given only with its kind is indexed`() {
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(sql(setOf(Triple("Person", "born", IndexKind.RANGE)), indexed = emptySet())))
    }

    @Test
    fun `a request gives each kind as the third item of an indexed property, a property twice for two`() {
        fun request(indexed: String) = CompileJson.compile(
            """{"store": "oracle", "graph": {"name": "g", "indexedProperties": $indexed}, "cypher": ${CypherJson.writeValueAsString(lookup)}, "parameters": {"b": 1907}}""",
        ).let { CypherJson.readTree(it)["sql"]?.textValue() ?: error(it) }
        assertEquals<Pair<Boolean, Boolean>>(false to true, pairs(request("""[["Person", "born", "range"]]""")))
        assertEquals<Pair<Boolean, Boolean>>(true to false, pairs(request("""[["Person", "born", "range"], ["Person", "born", "unique"]]""")))
        assertEquals<Pair<Boolean, Boolean>>(true to true, pairs(request("""[["Person", "born"]]""")))
        assertEquals(sql(emptySet()), request("""[["Person", "born"]]"""))
        val refused = CompileJson.compile("""{"store": "oracle", "graph": {"name": "g", "indexedProperties": [["Person", "born", "hash"]]}, "cypher": "RETURN 1"}""")
        assertTrue(refused.contains("""\"range\" or \"unique\""""), refused)
        assertThrows<Exception> { IndexKind.valueOf("HASH") }
    }
}
