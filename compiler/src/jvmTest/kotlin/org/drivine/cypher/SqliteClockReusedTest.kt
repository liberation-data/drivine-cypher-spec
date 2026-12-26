package org.drivine.cypher

import org.drivine.cypher.sql.SqliteCypherCompiler
import kotlin.test.Test
import kotlin.test.assertNotEquals

/**
 * SQLite's SQL holds the moment a statement is compiled, its clock (`datetime()`, `date()` …): a compiler kept for more than
 * one statement wrote the moment it was made into each, so a statement compiled later read a clock from before (#976). Each
 * statement's is now read as it starts.
 */
class SqliteClockReusedTest {

    @Test
    fun aReusedSqliteCompilerWritesTheMomentEachStatementIsCompiled() {
        val compiler = SqliteCypherCompiler("g")
        val first = compiler.compile("RETURN datetime() AS now").sql
        Thread.sleep(5)
        assertNotEquals(first, compiler.compile("RETURN datetime() AS now").sql)
    }
}
