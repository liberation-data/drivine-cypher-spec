package org.drivine.cypher.sql

import org.drivine.cypher.store.OracleSql
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * On Oracle, a list's or a map's key, where it is worked out in a column of its own, writes each integer of 16 to 19 digits that
 * is exactly a double, from 2^53 in magnitude, as Oracle writes that double: so `[9007199254740992]` is keyed as
 * `[9007199254740992.0]`, whose text is `[{"$numberDouble":9007199254740993}]`, as Neo4j finds them equal, and
 * `[9007199254740993]` stays apart (liberation-data/drivine-cypher-spec#587). A group's, a `DISTINCT`'s and `count(DISTINCT …)`'s
 * views, a `UNION`'s key columns and `collect(DISTINCT …)`'s layer do; where the key is written out where it is read, as Oracle
 * allows no subquery there (ORA-22818), it does not, and Postgres and SQLite are as before.
 */
class OracleWholeDoublesWrittenTest {

    private val compiler = OracleCypherCompiler("g", true, true, emptySet())

    private fun oracle(cypher: String) = OracleCypherCompiler("g", true, true, emptySet()).compile(cypher, emptyMap()).sql

    /**
     * The texts [sql] writes integers in as doubles, each by the column it reads: `gk1u.u`, `ku.u`. Each is tested first by its
     * length and a `TRANSLATE` of its digits, which cost less than the regular expression after them.
     */
    private fun rewritten(sql: String) =
        Regex("""CASE WHEN LENGTHB\((\w+\.u)\) >= 16 AND INSTR\(TRANSLATE\(\1, '0123456789', '##########'\), '################'\) > 0 """ +
            """AND REGEXP_LIKE\(\1, '\(\^\|\[\^\.0-9\]\)\[0-9\]\{16\}'\) THEN \(SELECT CASE WHEN COUNT\(""").findAll(sql).map { it.groupValues[1] }.toList()

    /** Whether [sql] writes any integer as a double. */
    private fun rewrites(sql: String) = "[0-9]{16}'" in sql || "CONNECT BY LEVEL <= REGEXP_COUNT(" in sql

    private fun partitions(sql: String) = Regex("""PARTITION BY (.*?) ORDER BY """).findAll(sql).map { it.groupValues[1] }.toList()

    @Test
    fun aGroupsAndADistinctsViewWritesTheIntegersOfItsTextAsDoubles() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l, count(*) AS c",
            "UNWIND [[9007199254740992], [9007199254740992.0]] AS l WITH l, count(*) AS c RETURN count(*)",
            "MATCH (n:K) WITH DISTINCT [n.k] AS l RETURN count(*)",
            "MATCH (n:K) WITH n ORDER BY n.s RETURN DISTINCT [n.k] AS l",
            "UNWIND [[9007199254740992], [9007199254740992.0]] AS l RETURN DISTINCT l",
        )) {
            val sql = oracle(cypher)
            val view = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)u\.v, CASE WHEN LENGTHB\(\1u\.u\) >= 16 AND """).find(sql)?.groupValues?.get(1)
            assertTrue(view != null && rewritten(sql) == listOf("${view}u.u"), "$cypher: $sql")
            // Its keys read the text so written, and the JSON where that is null.
            assertTrue("THEN CAST($view.t AS VARCHAR2(4000)) ELSE 'h' || RAWTOHEX(STANDARD_HASH($view.t, 'SHA256')) END" in sql, "$cypher: $sql")
            assertTrue("CASE WHEN $view.t IS NULL THEN $view.v END" in sql && "$view.e" !in sql, "$cypher: $sql")
        }
    }

    @Test
    fun countDistinctsViewHashesTheTextItsIntegersAreWrittenAsDoublesIn() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "UNWIND [[9007199254740992], [9007199254740992.0]] AS l RETURN count(DISTINCT l)",
        )) {
            val sql = oracle(cypher)
            val view = Regex("""CROSS JOIN LATERAL \(SELECT /\*\+ NO_MERGE \*/ (gk\d+)k\.v, \1k\.t, NULLIF\(STANDARD_HASH\(\1k\.t, 'SHA256'\)""").find(sql)?.groupValues?.get(1)
            assertTrue(view != null && rewritten(sql) == listOf("${view}u.u"), "$cypher: $sql")
            assertTrue("(count(DISTINCT $view.h) + count(DISTINCT CASE WHEN $view.t IS NULL THEN $view.v END))" in sql, "$cypher: $sql")
        }
    }

    @Test
    fun aUnionsKeyColumnsReadTextsWhoseIntegersAreWrittenAsDoubles() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "CALL { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l } RETURN count(*)",
            "RETURN COUNT { MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l }",
            "UNWIND [[9007199254740992]] AS l RETURN l AS k UNION UNWIND [[9007199254740992.0]] AS l RETURN l AS k",
        )) {
            val sql = oracle(cypher)
            // In CALL { … }, each query keeps its rows distinct too, by a view of its own: each view writes them.
            assertTrue(rewritten(sql).size >= 2 && rewritten(sql).all { Regex("""gk\d+u\.u""").matches(it) }, "$cypher: $sql")
            assertTrue(partitions(sql).isNotEmpty() && partitions(sql).all { keys -> keys.split(", ").all { Regex("""u\.\w+""").matches(it) } }, "$cypher: $sql")
        }
    }

    @Test
    fun collectDistinctOfListsWritesTheIntegersOfEachItemsTextAsDoubles() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
            "UNWIND [[9007199254740992], [9007199254740992.0]] AS l RETURN collect(DISTINCT l)",
        )) {
            val sql = oracle(cypher)
            assertEquals(listOf("ku.u"), rewritten(sql), "$cypher: $sql")
            assertTrue("FROM (SELECT /*+ NO_MERGE */ kt.item_no, kt.v AS item, CASE WHEN LENGTHB(kt.t) <= 4000 THEN CAST(kt.t AS VARCHAR2(4000))" in sql, "$cypher: $sql")
            assertTrue("CASE WHEN kt.t IS NULL THEN kt.v END AS k2" in sql && partitions(sql).single() == "k.k1, k.k2", "$cypher: $sql")
        }
        // An item of a kind the statement doesn't know is keyed where it is read, as before.
        val open = oracle("MATCH (n:K) RETURN collect(DISTINCT n.k) AS c")
        assertTrue("FROM (SELECT /*+ NO_MERGE */ e.item_no, e.item, " in open && !rewrites(open), open)
    }

    @Test
    fun aKeyWrittenOutWhereItIsReadWritesNoIntegerAsADouble() {
        for (cypher in listOf(
            // No source to join a view beside.
            "RETURN [1.0] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "CALL { RETURN [9007199254740992] AS k UNION RETURN [9007199254740992.0] AS k } RETURN count(*)",
            "RETURN count(DISTINCT [9007199254740992]) AS c",
            // Beside a variable-length walk.
            "MATCH (a:K)-[*1..2]->(b:K) RETURN count(DISTINCT [b.k]) AS c",
            "MATCH (a:K)-[*1..2]->(n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            // A list that holds a subquery.
            "MATCH (n:K) RETURN count(DISTINCT [(n)-->(m) | m.k]) AS c",
            // A value of a kind the statement doesn't know: a group's, a DISTINCT's, a count's, a UNION's.
            "MATCH (n:K) RETURN n.l AS l, count(*) AS c",
            "MATCH (n:K) RETURN DISTINCT n.l AS l",
            "MATCH (n:K) RETURN count(DISTINCT n.l) AS c",
            "MATCH (n:K) RETURN n.k AS k UNION MATCH (m:K) RETURN m.k AS k",
        )) {
            val sql = oracle(cypher)
            assertFalse(rewrites(sql), "$cypher: $sql")
        }
    }

    @Test
    fun aStatementThatWritesWritesTheIntegersOfItsKeysTextAsDoubles() {
        // A write's block reads its keys of the same views, in plain SQL (drivine-cypher-spec#587, item 4), so its integers are
        // written as doubles there too.
        for (cypher in listOf(
            "MATCH (n:K) CREATE (:X) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) CREATE (:X) WITH [n.k] AS l, count(*) AS c RETURN c",
            "UNWIND [[9007199254740992], [9007199254740992.0]] AS l WITH DISTINCT l CREATE (:X {l: l}) RETURN count(*)",
            // The step of a reduce(), a query of the function's own.
            "RETURN reduce(s = 0, x IN [1] | s + COUNT { UNWIND [[9007199254740992], [9007199254740992.0]] AS l WITH DISTINCT l RETURN l }) AS r",
        )) {
            val sql = oracle(cypher)
            assertTrue(rewritten(sql).isNotEmpty(), "$cypher: $sql")
        }
    }

    @Test
    fun theRewriteReadsTokensWholeAndChecksEachIsADoubleExactly() {
        val compiled = oracle("MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c")
        // Read as its view's name were gk1.
        val sql = compiled.replace(Regex("""\bgk\d+(?=[a-z]*\.)"""), "gk1")
        // Each integer read as the NUMBER it is and the double it makes, equal by halves at 2^32, as an index reads a double.
        assertTrue("CASE WHEN REGEXP_LIKE(gk1uy.tk, '^-?[0-9]{16,19}$') THEN TO_NUMBER(gk1uy.tk) END AS n" in sql, sql)
        assertTrue("CASE WHEN REGEXP_LIKE(gk1uy.tk, '^-?[0-9]{16,19}$') THEN TO_BINARY_DOUBLE(gk1uy.tk) END AS d" in sql, sql)
        assertTrue(
            "CASE WHEN ABS(gk1ux.n) >= 9007199254740992 AND ABS(gk1ux.n) <= 9223372036854775808 AND ${OracleSql.wholeNumber("gk1ux.d")} = gk1ux.n " +
                "THEN JSON_SERIALIZE(JSON_SCALAR(gk1ux.d) EXTENDED) END AS w" in sql, sql,
        )
        // No text cut short: as it was where nothing is written, and past what LISTAGG gives, not null, which would key it by
        // its JSON, where [1.0e-200] is one with [0] (drivine-cypher-spec#582).
        assertTrue(
            "SELECT CASE WHEN COUNT(gk1uw.w) = 0 THEN gk1u.u WHEN SUM(LENGTHB(COALESCE(gk1uw.w, gk1uw.tk))) <= 4000 " +
                "THEN LISTAGG(COALESCE(gk1uw.w, gk1uw.tk) ON OVERFLOW TRUNCATE '' WITHOUT COUNT) WITHIN GROUP (ORDER BY gk1uw.lv) ELSE gk1u.u END" in sql, sql,
        )
        assertTrue("CONNECT BY LEVEL <= REGEXP_COUNT(gk1u.u, '" in sql && ") ELSE gk1u.u END AS t" in sql, sql)
        // Only a text with 16 digits in a row that are no fraction's runs it.
        val gate = Regex(Regex("""AND REGEXP_LIKE\(gk1u\.u, '([^']*)'\) THEN \(SELECT""").find(sql)!!.groupValues[1])
        assertEquals(
            listOf(true, true, true, true, false, false),
            listOf("[9007199254740992]", "{\"a\":-9007199254740992}", "[\"1234567890123456\"]", "{\"${'$'}numberDouble\":9007199254740993}", "[0.33333333333333331]", "[123456789012345]")
                .map { gate.containsMatchIn(it) },
        )
        // Its length and its digits translated to '#' are tested first, as Oracle reads them: they let through each text the
        // regular expression does, at 16 bytes and with '#' in it too, and stop one shorter or with no 16 digits in a row.
        assertTrue("LENGTHB(gk1u.u) >= 16 AND INSTR(TRANSLATE(gk1u.u, '0123456789', '##########'), '################') > 0 AND REGEXP_LIKE(" in sql, sql)
        fun cheap(t: String) = t.encodeToByteArray().size >= 16 && "################" in t.map { if (it in '0'..'9') '#' else it }.joinToString("")
        val texts = listOf(
            "[9007199254740992]", "[1234567890123456]", "1234567890123456", "[\"#######\",12345678901234567]", "[\"12345678########\"]",
            "[\"################\"]", "[0.33333333333333331]", "[123456789012345]", "[\"ключ\",123456789012345]", "[\"#\",1,2]",
        )
        assertEquals(listOf(true, true, true, true, false, false, false, false, false, false), texts.map { cheap(it) && gate.containsMatchIn(it) })
        assertTrue(texts.filter { gate.containsMatchIn(it) }.all { cheap(it) })
        assertEquals(listOf(true, true, false), listOf("[\"12345678########\"]", "[\"################\"]", "[123456789012345]").map { cheap(it) })
    }

    @Test
    fun theTokensAreTheTextsOwnAndOnlyAPlainIntegerIsACandidate() {
        val sql = oracle("MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c")
        val pattern = Regex("""REGEXP_SUBSTR\(gk\d+u\.u, '([^']*)', 1, LEVEL, 'n'\)""").find(sql)!!.groupValues[1]
        val candidate = Regex("^-?[0-9]{16,19}$")
        val text = """{"$${'$'}k9007199254740992":"a\"9007199254740992\\","9007199254740992":[9007199254740992,""" +
            """{"${'$'}numberDouble":9007199254740993},0.12345678901234567,1.2345678901234567E+300,-9223372036854775808,""" +
            """12345678901234567890,"ключ 1234567890123456"],"b":{"${'$'}numberDouble":"Nan"}}"""
        val tokens = Regex(pattern, RegexOption.DOT_MATCHES_ALL).findAll(text).map { it.value }.toList()
        // Each character in one token, in order: the text put back is the text.
        assertEquals(text, tokens.joinToString(""))
        // Only the integers outside texts, a double's member and a fraction's or an exponent's digits.
        assertEquals(listOf("9007199254740992", "-9223372036854775808"), tokens.filter { candidate.matches(it) })
        assertTrue("""{"${'$'}numberDouble":9007199254740993}""" in tokens && "12345678901234567890" in tokens, tokens.toString())
    }

    @Test
    fun postgresAndSqliteAreAsBefore() {
        for (cypher in listOf(
            "MATCH (n:K) RETURN [n.k] AS l, count(*) AS c",
            "MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c",
            "MATCH (n:K) RETURN [n.k] AS l UNION MATCH (m:K) RETURN [m.k] AS l",
            "MATCH (n:K) RETURN n.s AS s, size(collect(DISTINCT [n.k])) AS c",
        )) {
            for (sql in listOf(PostgresCypherCompiler("g").compile(cypher, emptyMap()).sql, SqliteCypherCompiler("g").compile(cypher, emptyMap()).sql)) {
                assertFalse(rewrites(sql) || "JSON_SCALAR" in sql, "$cypher: $sql")
            }
        }
        // One compiler, reused, writes the same.
        assertEquals(oracle("MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c"), compiler.compile("MATCH (n:K) RETURN count(DISTINCT [n.k]) AS c", emptyMap()).sql)
    }
}
