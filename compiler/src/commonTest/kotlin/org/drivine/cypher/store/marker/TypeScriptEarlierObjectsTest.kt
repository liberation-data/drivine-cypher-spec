package org.drivine.cypher.store.marker

import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.ddl.SqliteDdl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The range indexes and uniqueness constraints Drivine for TypeScript 3.0 to 3.2 made on Oracle, recorded as `RANGE` and
 * `UNIQUE` (liberation-data/drivine-cypher-spec#999): layout 1's objects, which a migration to layout 2 drops with their
 * records, and which [OracleDdl.ensuring] drops on a store already migrated.
 *
 * Their names, as it wrote them (`OracleSchemaGrammar.objectName`): `${graph}_r_<hash>` or `${graph}_u_<hash>`, upper cased,
 * the hash the first twelve hex digits of the SHA-1 of the kind, the label and the properties joined by NUL. For the graph
 * `drivine`, `RANGE` on `Person.name` and `UNIQUE` on `Person.email`.
 */
class TypeScriptEarlierObjectsTest {

    private val range = "DRIVINE_R_7E239E65E3EA"
    private val unique = "DRIVINE_U_B60DBBF26C2B"

    private val oracle = OracleDdl("drivine")

    private fun rows(vararg names: String) = names.map { mapOf("name" to it, "type" to "INDEX") }

    private fun old(ddl: SqlStoreDdl, vararg names: String) = StoreLayout.oldObjects(ddl, rows(*names)).map { it.first }

    @Test
    fun oracleListsTheTypeScriptRangeAndUniqueIndexesAsLayoutOnesAndDropsThemWithTheirRecords() {
        // As Oracle's layoutObjects lists them, lowercased, and as Oracle holds them.
        for (name in listOf(range, unique, range.lowercase(), unique.lowercase())) {
            assertEquals(listOf(name to "INDEX"), StoreLayout.oldObjects(oracle, rows(name)), name)
        }
        val listed = rows(range.lowercase(), unique.lowercase())
        assertEquals(
            listOf(
                "DROP INDEX IF EXISTS ${range.lowercase()}",
                "DROP INDEX IF EXISTS ${unique.lowercase()}",
                "DELETE FROM drivine_schema WHERE LOWER(object_name) IN ('${range.lowercase()}', '${unique.lowercase()}') " +
                    "OR LOWER(JSON_VALUE(details, '$.labelled')) IN ('${range.lowercase()}', '${unique.lowercase()}')",
            ),
            StoreLayout.drops(oracle, listed),
        )
        // An empty graph holding them, with no stamp, is stamped once they are dropped (row 10), not taken as new (row 9);
        // one stamped layout 1 and empty drops them as it is restamped (row 6).
        val stamp = StoreLayout.verdict("ORACLE", "drivine", emptyList(), false, listed, oracle)
        assertTrue(stamp is StoreLayout.Verdict.Stamp && stamp.drops == StoreLayout.drops(oracle, listed), "$stamp")
        val restamp = StoreLayout.verdict("ORACLE", "drivine", listOf(mapOf("layout" to 1)), false, listed, oracle)
        assertTrue(restamp is StoreLayout.Verdict.Stamp && restamp.drops == StoreLayout.drops(oracle, listed), "$restamp")
        // A stamp of layout 2 is current: the ensure drops them there.
        assertEquals(StoreLayout.Verdict.Current, StoreLayout.verdict("ORACLE", "drivine", listOf(mapOf("layout" to 2)), false, listed, oracle))
    }

    @Test
    fun noOtherNameIsTakenForOne() {
        val others = listOf(
            // A user's index of a shape near it: a hash too short, too long, not hex, or a readable part before it.
            "drivine_r_abc", "drivine_r_7e239e65e3e", "drivine_r_7e239e65e3eab", "drivine_r_7e239e65e3eg",
            "drivine_r_person_7e239e65e3ea", "drivine_x_7e239e65e3ea", "drivine_ru_7e239e65e3ea", "drivine__r_7e239e65e3ea",
            // Another graph's: one whose name begins with this one's, and one this one's name begins with.
            "drivine_t_r_7e239e65e3ea", "drivine_r_r_7e239e65e3ea", "drivin_r_7e239e65e3ea", "other_r_7e239e65e3ea",
            // The objects of what makes the store, whose names begin with the graph's.
            "drivine_node_labels", "drivine_edge_src", "drivine_schema", "drivine_lock2",
        )
        for (name in others) assertEquals(emptyList(), old(oracle, name, name.uppercase()), name)
        assertEquals(emptyList(), StoreLayout.drops(oracle, rows(*others.toTypedArray())))
        // Only Oracle had them: Postgres and SQLite take none of these names for layout 1's.
        for (ddl in listOf(PostgresDdl("drivine"), SqliteDdl("drivine"))) {
            assertEquals(emptyList(), old(ddl, range, unique, range.lowercase(), unique.lowercase()), ddl.engine)
            assertEquals(StoreLayout.Verdict.Current, StoreLayout.verdict(StoreStamp.engine(ddl), "drivine", emptyList(), false, rows(range.lowercase()), ddl))
        }
        // Layout 1's names the module generated are still dropped beside them, in the order listed.
        assertEquals(
            listOf("drivine_ix_personname_44ce5436", range.lowercase()),
            old(oracle, "drivine_ix_personname_44ce5436", range.lowercase(), "drivine_ix2_personname_44ce5436"),
        )
    }

    /**
     * On a store already of layout 2, [OracleDdl.ensuring] drops any such index of the graph's node table, and deletes the
     * catalog records of kind `RANGE` or `UNIQUE` naming one, by the same pattern, matched as Oracle holds the names: upper
     * case, as TypeScript wrote them unquoted. It's Oracle's `REGEXP_LIKE`, read here by Kotlin's, as the pattern is one
     * both read alike: anchors, a class and a count.
     */
    @Test
    fun oraclesEnsureDropsTheLeftoversOfThisGraphAndDeletesTheirRecords() {
        val pattern = "^DRIVINE_[RU]_[0-9A-F]{12}\$"
        val drop = """
            FOR it IN (SELECT index_name FROM user_indexes WHERE table_name = 'DRIVINE_NODE' AND REGEXP_LIKE(index_name, '$pattern', 'c')) LOOP
                make('DROP INDEX IF EXISTS "' || it.index_name || '"');
            END LOOP;
            EXECUTE IMMEDIATE 'DELETE FROM drivine_schema WHERE kind IN (''RANGE'', ''UNIQUE'') AND REGEXP_LIKE(object_name, ''$pattern'', ''c'')';
            COMMIT;
        """.trimIndent().lines().map { it.trim() } + "END;"
        // Committed in the block, as a write of rows, unlike DDL, isn't committed as it runs: a driver that doesn't
        // auto-commit a block (node-oracledb's and python-oracledb's default) would otherwise leave its rows locked, holding
        // up another session's ensure on them, until the connection's next commit or rollback, which would undo it.
        // Last in the block, line by line, whatever the block's indent.
        assertEquals(drop, oracle.ensuring.lines().map { it.trim() }.takeLast(drop.size), oracle.ensuring.takeLast(800))
        // Once each: not inside the block that makes a new store, which a migrated one skips.
        assertEquals(1, Regex(Regex.escape("DROP INDEX IF EXISTS")).findAll(oracle.ensuring).count())
        val regex = Regex(pattern)
        for (name in listOf(range, unique)) assertTrue(regex.matches(name), name)
        for (name in listOf(range.lowercase(), "DRIVINE_R_ABC", "DRIVINE_R_7E239E65E3EAB", "DRIVINE_X_7E239E65E3EA", "DRIVINE_T_R_7E239E65E3EA",
            "OTHER_R_7E239E65E3EA", "DRIVINE_IX2_PERSONNAME_44CE5436", "DRIVINE_NODE_LABELS")) {
            assertTrue(!regex.matches(name), name)
        }
        // Another graph's ensure reads its own node table and names only.
        val other = OracleDdl("Other_g").ensuring
        assertTrue("table_name = 'OTHER_G_NODE' AND REGEXP_LIKE(index_name, '^OTHER_G_[RU]_[0-9A-F]{12}\$', 'c')" in other)
        assertTrue("DELETE FROM Other_g_schema WHERE kind IN (''RANGE'', ''UNIQUE'') AND REGEXP_LIKE(object_name, ''^OTHER_G_[RU]_[0-9A-F]{12}\$'', ''c'')" in other)
    }
}
