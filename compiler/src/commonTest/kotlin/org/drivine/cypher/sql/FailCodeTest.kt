package org.drivine.cypher.sql

import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The fail channel's code (liberation-data/drivine-cypher-spec#1019): its text, its reading out of a store's error, and deferred sites. */
class FailCodeTest {

    @Test
    fun `a failure's text is its code a bar and its message and a code of more than one cause chains them`() {
        assertEquals("22G03>22N01|A condition is", FailCode.TYPE_MISMATCH("A condition is").text)
        assertEquals("25N13|x", FailCode.DELETED_ENTITY("x").payload())
        assertEquals("52N37", FailCode.VECTOR_TYPE.gqlStatus)
        assertEquals(listOf("22N38", "22N01"), FailCode.VECTOR_TYPE.causes)
        assertEquals(emptyList(), FailCode.DRIVINE_NOT_HELD.causes)
    }

    @Test
    fun `the code is read out of each store's words around it and a token that is no code is none`() {
        assertEquals(FailCode.ARGUMENT_TYPE, FailCode.of("ERROR: invalid input syntax for type integer: \"22N38>22N01|head() of a number\""))
        assertEquals(FailCode.MERGE_NULL, FailCode.of("ORA-20000: 22G03>22N31|Cannot merge\nORA-06512: at line 3"))
        assertEquals(FailCode.DRIVINE_NOT_HELD, FailCode.of("DRIVINE_NOT_HELD|A year"))
        assertEquals(FailCode.TYPE_MISMATCH, FailCode.of("ERROR: 22G03>22N01|a: 25N13|b"))
        assertNull(FailCode.of("ERROR: division by zero"))
        assertNull(FailCode.of("ERROR: \"ABCDE|x\""))
        assertNull(FailCode.of("ERROR: 22G03>22N01 without a bar"))
    }

    @Test
    fun `the code is read anywhere in the store's error but its context and not out of the SQL its context quotes`() {
        // A write's procedure fails with the store's own error; its Where: quotes the procedure's SQL, which holds another
        // site's failure text (measured, Postgres 17, `SET p.t = date({year: 2021, month: 4, day: (30 + p.n)})`).
        val quoted = "CAST(CAST(concat('22007>22N11|A year is from -999999999 to 999999999, as in Neo4j: ', CAST(y AS text)) AS integer)"
        val write = "ERROR: date/time field value out of range: \"2021-04-31\"\n  Where: SQL statement \"SELECT $quoted\"\nPL/pgSQL function pg_temp_3.drivine_cypher_1(jsonb) line 37 at SQL statement"
        assertEquals("ERROR: date/time field value out of range: \"2021-04-31\"", FailCode.beforeContext(write))
        assertNull(FailCode.of(write))
        // As a host that joins the lines writes it, as libpq writes it, and of a Detail: or a Hint: before it.
        assertNull(FailCode.of(write.replace("\n", "   ")))
        assertNull(FailCode.of("ERROR:  date/time field value out of range: \"2021-04-31\"\nCONTEXT:  SQL statement \"SELECT $quoted\""))
        assertNull(FailCode.of("ERROR: date/time field value out of range: \"2021-04-32\"   Hint: Perhaps you need a different \"datestyle\" setting.   Where: SQL statement \"SELECT $quoted\""))
        assertNull(FailCode.of("ERROR: duplicate key value violates unique constraint \"k\"\n  Detail: Key (k)=(22G03>22N01|x) already exists."))
        // The failure raised is still read where its context quotes another.
        assertEquals(FailCode.TEMPORAL_FIELD_RANGE, FailCode.of("ERROR: 22007>22N11|A year is from -999999999 to 999999999, as in Neo4j: 1000000000   Where: SQL statement \"SELECT 'G1001|x'\""))
        assertEquals(FailCode.MERGE_NULL, FailCode.of("ERROR: 22G03>22N31|Cannot merge\n  Where: PL/pgSQL function f(jsonb) line 34 at RAISE"))
        // Oracle: its call stack, ORA-06512 and every line after it, is context, joined or not; the lines before it are read.
        assertNull(FailCode.of("ORA-01839: date not valid for month specified\nORA-06512: at line 37 '22007>22N11|x'"))
        assertNull(FailCode.of("ORA-01839: date not valid for month specified ORA-06512: at line 37 '22007>22N11|x'"))
        assertEquals(FailCode.TYPE_MISMATCH, FailCode.of("ORA-06502: PL/SQL: numeric or value error\nORA-20419: 22G03>22N01|x\nORA-06512: at line 3 '25N13|y'"))
        assertEquals(FailCode.TYPE_MISMATCH, FailCode.of("SQLException: ORA-20419: 22G03>22N01|x ORA-06512: at \"DRIVINE.G_FAIL\", line 6"))
        // ORA-01722 gives the text in its ORA-03302 detail line, before its call stack.
        val cast = "ORA-01722: unable to convert string value containing '2' to a number\nORA-03302: (ORA-01722 details) invalid string value: 22N38>22N03|left() takes a length from 0 to 2147483647, as in Neo4j. -1\n\nhttps://docs.oracle.com/error-help/db/ora-01722/"
        assertEquals(FailCode.ARGUMENT_VALUE, FailCode.of(cast))
        assertEquals(FailCode.ARGUMENT_VALUE, FailCode.of(cast.replace("\n", " ")))
        assertNull(FailCode.of("ORA-01722: unable to convert string value containing '2' to a number\nORA-06512: at line 3 '22N38>22N03|x'"))
        assertNull(FailCode.of("ORA-01722: unable to convert string value containing 'a' to a number\nORA-03302: (ORA-01722 details) invalid string value: abc\nORA-06512: at line 3 '22N38>22N03|x'"))
        // SQLite's error has no context: its message is read whole.
        assertEquals(FailCode.TYPE_MISMATCH, FailCode.of("[SQLITE_ERROR] SQL error or missing database (22G03>22N01|A condition is a truth value)"))
    }

    @Test
    fun `a failure whose Neo4j error code is not its code's carries it after the chain and a host reads it out`() {
        val toInteger = FailCode.NUMBER_RANGE("integer, 1e20, is too large", FailCode.TO_INTEGER_RANGE)
        assertEquals("22003>22N03;Neo.ClientError.Statement.TypeError|integer, 1e20, is too large", toInteger.text)
        // The code's own is written as before, the chain alone.
        assertEquals("22003>22N03|x", FailCode.NUMBER_RANGE("x", "Neo.ClientError.Statement.ArgumentError").text)
        assertEquals(Carried(FailCode.NUMBER_RANGE, FailCode.TO_INTEGER_RANGE), FailCode.carried("ERROR: invalid input syntax for type integer: \"${toInteger.text}\""))
        assertEquals(Carried(FailCode.NUMBER_RANGE, "Neo.ClientError.Statement.ArgumentError"), FailCode.carried("ORA-20419: 22003>22N03|x"))
        assertEquals(Carried(FailCode.DRIVINE_NOT_HELD, null), FailCode.carried("DRIVINE_NOT_HELD|A year"))
        assertEquals(FailCode.INVALID_VALUE, FailCode.of("22000>22N11;${FailCode.REGEX_INVALID}|Invalid Regex: ["))
        // An error code of no form of Neo4j's carries no code; Drivine's own takes none, and another is of Neo4j's form.
        assertNull(FailCode.of("22003>22N03;TypeError|x"))
        assertFails { FailCode.DRIVINE_NOT_HELD("x", FailCode.TO_INTEGER_RANGE) }
        assertFails { FailCode.NUMBER_RANGE("x", "TypeError") }
        assertFails { FailCode.NUMBER_RANGE("x", null) }
        // A message that holds a `;` or an error code of Neo4j's is the message: the error code read is the one after the chain.
        assertEquals(Carried(FailCode.NUMBER_RANGE, "Neo.ClientError.Statement.ArgumentError"), FailCode.carried("22003>22N03|a;Neo.ClientError.Statement.TypeError|b"))
        assertEquals(Carried(FailCode.NUMBER_RANGE, FailCode.TO_INTEGER_RANGE), FailCode.carried(FailCode.NUMBER_RANGE("a;Neo.X.Y.Z|b", FailCode.TO_INTEGER_RANGE).text))
        // An error code of more parts than Neo4j's, or with more text before the bar, carries no code; nor does the chain alone mid-word.
        assertNull(FailCode.of("22003>22N03;Neo.ClientError.Statement.TypeError.More|x"))
        assertNull(FailCode.of("22003>22N03;Neo.ClientError.Statement.TypeError x|x"))
        assertNull(FailCode.of("x22003>22N03;Neo.ClientError.Statement.TypeError|x"))
        // A chain of several causes takes one too.
        assertEquals(Carried(FailCode.VECTOR_TYPE, "Neo.ClientError.Statement.SemanticError"), FailCode.carried("ORA-20419: 52N37>22N38>22N01;Neo.ClientError.Statement.SemanticError|x"))
        // Drivine's own carries none, even where a text the compiler never writes gives one after it.
        assertEquals(Carried(FailCode.DRIVINE_NOT_HELD, null), FailCode.carried("DRIVINE_NOT_HELD;Neo.ClientError.Statement.TypeError|A year"))
        // A deferred site of its own error code is another site.
        val sites = FailureSites()
        assertEquals(1, sites.site(FailCode.NUMBER_RANGE("x")))
        assertEquals(2, sites.site(FailCode.NUMBER_RANGE("x", FailCode.TO_INTEGER_RANGE)))
    }

    @Test
    fun `deferred sites are numbered from 1 once each and their CASE gives the eager failure's text`() {
        val sites = FailureSites()
        assertNull(sites.payloads("k") { "'$it'" })
        val merge = FailCode.MERGE_NULL("Cannot merge")
        assertEquals(1, sites.site(merge))
        assertEquals(2, sites.site(FailCode.DELETE_CONNECTED("A node is deleted")))
        assertEquals(1, sites.site(FailCode.MERGE_NULL("Cannot merge")))
        val case = sites.payloads("cy_bad") { "'${it.replace("'", "''")}'" }!!
        assertEquals("CASE cy_bad WHEN 1 THEN '22G03>22N31|Cannot merge' WHEN 2 THEN 'G1001|A node is deleted' END", case)
        assertContains(case, merge.text)
    }

    @Test
    fun `a failure in a function the store keeps has no code and the same failure written out in a statement has`() {
        // The functions' bodies are the store layout the three libraries share: a code in them moves PostgresDdl.VERSION and
        // Oracle's function versions, so they keep the text they had until the store layout next changes.
        val postgres = PostgresDdl("g").ddl
        val oracle = OracleDdl("g").functions
        val bodies = mapOf(
            "postgres list_text" to postgres.single { "FUNCTION g_list_text(" in it },
            "postgres temporal_arith" to postgres.single { "FUNCTION g_temporal_arith(" in it },
            "postgres held" to postgres.single { "FUNCTION g_held(" in it },
            "oracle list_text" to oracle.single { "FUNCTION g_list_text(" in it },
            "oracle temporal_arith" to oracle.single { "FUNCTION g_temporal_arith(" in it },
        )
        for ((name, body) in bodies) assertNull(FailCode.of(body), name)
        // Each fails with its message, as it did.
        assertContains(bodies.getValue("postgres list_text"), SqliteCypherValues.LIST_TEXT_HELD)
        assertContains(bodies.getValue("oracle list_text"), SqliteCypherValues.LIST_TEXT_HELD)
        assertContains(bodies.getValue("postgres temporal_arith"), "RAISE EXCEPTION ''${TemporalArithmeticFunction.UNDEFINED} %")
        assertContains(bodies.getValue("postgres held"), Temporals.SUB_MICRO.replace("'", "''''"))
        // A statement where the store keeps none of them writes the same SQL out, each failure with its code.
        val coded = FailCode.DRIVINE_NOT_HELD(SqliteCypherValues.LIST_TEXT_HELD).text
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g", true, true, emptySet(), null, false, false, false, temporalArithmeticStored = false))) {
            val sql = compiler.compile("MATCH (n) RETURN toString(n.x)").sql
            assertFalse("g_list_text(" in sql, sql)
            assertContains(sql, coded, message = compiler::class.simpleName)
        }
        val parameters = mapOf("x" to TemporalValue(Temporal.DATE, "2024-01-31"), "y" to TemporalValue(Temporal.DURATION, "P1D"))
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g", true, true))) {
            val inline = compiler.apply { inlineTemporalArithmetic = true }.compile("RETURN \$x + \$y AS r", parameters).sql
            assertNotNull(FailCode.of(inline), inline)
        }
    }
}
