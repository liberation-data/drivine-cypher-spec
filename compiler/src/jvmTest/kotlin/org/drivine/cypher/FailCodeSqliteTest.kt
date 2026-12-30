package org.drivine.cypher

import org.drivine.cypher.sql.FailCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each statement Neo4j 2026.11.0 failed as it ran, run on SQLite, fails with the code Neo4j gave it (liberation-data/drivine-cypher-spec#1019):
 * the store's error, as SQLite's driver gives it, carries the code [FailCode.of] reads, where a site was given one by what Neo4j gave.
 */
class FailCodeSqliteTest {

    @Test
    fun `each statement Neo4j fails as it runs fails on SQLite with Neo4j's code`() {
        val wrong = mutableListOf<String>()
        fun expect(statement: String, code: FailCode?) = SqliteStore().use { store ->
            store.run(seed)
            val outcome = store.run(statement)
            val read = if (outcome.startsWith("fails: ")) FailCode.of(outcome) else null
            if (read != code || !outcome.startsWith("fails: ")) wrong += "$statement: ${code?.code} wanted, ${read?.code} read, of $outcome"
        }
        for ((statement, code) in reads) expect(written(statement), code)
        for ((statement, code) in writes) expect(statement, code)
        for ((statement, _) in gathered) expect(written(statement), FailCode.TYPE_MISMATCH)
        for ((statement, _) in pending) expect(written(statement), null)
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `a year past Neo4j's given by a parameter fails with Neo4j's code, and Neo4j's last year with Drivine's own`() {
        // Neo4j 2026.11.0 fails a year past 999999999 or before -999999999 as out of its range (22007>22N11), the week-based
        // year too; it makes a date of 999999999, which no store holds.
        val wrong = mutableListOf<String>()
        val cases = listOf(
            Triple("RETURN date({year: ${'$'}y})", 1000000000L, FailCode.TEMPORAL_FIELD_RANGE),
            Triple("RETURN date({year: ${'$'}y})", -1000000000L, FailCode.TEMPORAL_FIELD_RANGE),
            Triple("RETURN date({year: ${'$'}y})", 999999999L, FailCode.DRIVINE_NOT_HELD),
            Triple("RETURN date({year: ${'$'}y})", -999999999L, FailCode.DRIVINE_NOT_HELD),
            Triple("RETURN date({year: ${'$'}y, week: 1})", 1000000000L, FailCode.TEMPORAL_FIELD_RANGE),
            Triple("RETURN localdatetime({year: ${'$'}y, ordinalDay: 1})", -1000000000L, FailCode.TEMPORAL_FIELD_RANGE),
        )
        for ((statement, year, code) in cases) SqliteStore().use { store ->
            store.run(seed)
            val outcome = store.run(written(statement), mapOf("y" to year))
            val read = if (outcome.startsWith("fails: ")) FailCode.of(outcome) else null
            if (read != code) wrong += "$statement, ${'$'}y = $year: ${code.code} wanted, ${read?.code} read, of $outcome"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `a statement over no rows fails nothing`() {
        SqliteStore().use { store ->
            store.run(seed)
            for ((statement, _) in reads + gathered + pending) assertEquals("[]", store.run(written(statement, 999)), statement)
        }
    }

    companion object {
        internal val seed = "CREATE (:P {id: 1, name: 'a', n: 1, f: 1.5, flag: true, xs: [1, 2], big: '99999999999999999999', " +
            "d: date('2020-01-31'), dur: duration('P1D')})-[:R {w: 1}]->(:P {id: 2, name: 'b'})"

        /**
         * Each statement, read over the seed's node 1 in a statement that writes (where one that only reads gives null, #453), and
         * the code Neo4j failed it with: each is failed where it is found.
         */
        internal val reads = listOf(
            "RETURN true + p.n" to FailCode.TYPE_MISMATCH,
            "RETURN p.name - 1" to FailCode.TYPE_MISMATCH,
            "RETURN p.flag + p.n" to FailCode.TYPE_MISMATCH,
            "WITH {a: 1} AS m, p RETURN m[p.f]" to FailCode.TYPE_MISMATCH,
            "RETURN p.xs[p.f]" to FailCode.TYPE_MISMATCH,
            "RETURN p.xs[p.name]" to FailCode.TYPE_MISMATCH,
            "WITH [1, 2] AS l, p RETURN l[p.flag]" to FailCode.TYPE_MISMATCH,
            "RETURN p.n.foo" to FailCode.TYPE_MISMATCH,
            "WITH [p, 1][p.n] AS x RETURN keys(x)" to FailCode.ARGUMENT_TYPE,
            "WITH [p, 1][p.n] AS x RETURN labels(x)" to FailCode.ARGUMENT_TYPE,
            "RETURN abs(-9223372036854775807 - p.n)" to FailCode.ARITHMETIC_OVERFLOW,
            "RETURN substring(p.name, -p.n)" to FailCode.ARGUMENT_VALUE,
            "RETURN left(p.name, -p.n)" to FailCode.ARGUMENT_VALUE,
            "RETURN substring(p.name, 0, 2147483647 + p.n)" to FailCode.NUMBER_RANGE,
            "RETURN round(1.5, -p.n)" to FailCode.ARGUMENT_VALUE,
            "RETURN round(1.5, 2147483647 + p.n)" to FailCode.NUMBER_RANGE,
            "RETURN date({year: p.f})" to FailCode.TEMPORAL_FIELD_TYPE,
            "RETURN date({year: 2020, month: p.name})" to FailCode.TEMPORAL_FIELD_TYPE,
            "RETURN duration({days: p.name})" to FailCode.DURATION_FIELD_TYPE,
            "RETURN duration({days: p.none})" to FailCode.TEMPORAL_FIELD_NULL,
            "RETURN datetime.fromepoch(p.none, 0)" to FailCode.TEMPORAL_CALL,
            "RETURN datetime.fromepoch(p.f, 0)" to FailCode.TEMPORAL_CALL,
            "RETURN datetime.fromepoch(p.name, 0)" to FailCode.COERCION,
            "RETURN datetime.fromepochmillis(p.name)" to FailCode.COERCION,
            "RETURN datetime({year: 2020, timezone: p.none})" to FailCode.TEMPORAL_FIELD_TYPE,
            "RETURN datetime({year: 2020, month: 12 + p.n, day: 1, time: localtime('10:00')})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localtime({hour: 1, minute: 0, second: 0, millisecond: 999 + p.n})" to FailCode.FRACTION_RANGE,
            "RETURN localtime({hour: 1, minute: 0, second: 0, nanosecond: -p.n})" to FailCode.FRACTION_RANGE,
            "RETURN duration.inDays(localtime({hour: p.n}), localtime({hour: 2}))" to FailCode.INVALID_VALUE,
            "RETURN duration({days: p.f / 0.0})" to FailCode.DURATION_OVERFLOW,
            "RETURN datetime.fromepoch(p.xs, 0)" to FailCode.COERCION,
            "RETURN datetime.fromepoch(p.flag, 0)" to FailCode.COERCION,
            "RETURN datetime.fromepoch(p.d, 0)" to FailCode.COERCION,
            "RETURN datetime.fromepochmillis(p.xs)" to FailCode.COERCION,
            "WITH p, [{a: 1}, 1][p.n - 1] AS x RETURN datetime.fromepochmillis(x)" to FailCode.COERCION,
            // A key read in reduce()'s step fails as it runs, not gathered.
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.hour)" to FailCode.INVALID_VALUE,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.timezone)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.dur, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.hour)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.n, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.hour)" to FailCode.TYPE_MISMATCH,
            "RETURN date({year: 9999 + p.n})" to FailCode.DRIVINE_NOT_HELD,
            "RETURN date({year: -999999998 - p.n})" to FailCode.DRIVINE_NOT_HELD,
            "RETURN date({year: 999999999 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: -999999999 - p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localdatetime({year: 999999999 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            // Neo4j's own last years, which the store holds none of, and the week, quarter and ordinal forms past them.
            "RETURN date({year: 999999998 + p.n})" to FailCode.DRIVINE_NOT_HELD,
            "RETURN datetime({year: 999999999 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 999999999 + p.n, week: 1})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 999999999 + p.n, quarter: 1})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 999999999 + p.n, ordinalDay: 1})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: -999999999 - p.n, ordinalDay: 1})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: -999999998 - p.n, week: 1})" to FailCode.DRIVINE_NOT_HELD,
            // A field of each kind read in reduce()'s step, as Neo4j 2026.11.0 failed each: one only another kind of date or time
            // has 22000>22N11, an epoch, a time zone, an offset or a duration's field 22G05>22N15.
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.epochSeconds)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.offsetMinutes)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.days)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.nanosecond)" to FailCode.INVALID_VALUE,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.HOUR)" to FailCode.INVALID_VALUE,
            "WITH p, [localtime('10:00'), 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.year)" to FailCode.INVALID_VALUE,
            "WITH p, [localtime('10:00'), 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.week)" to FailCode.INVALID_VALUE,
            "WITH p, [localtime('10:00'), 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.timezone)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [localtime('10:00'), 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.epochSeconds)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [localtime('10:00'), 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.hours)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [p.dur, 1][p.n - 1] AS x RETURN reduce(a = 0, y IN [1] | x.timezone)" to FailCode.TEMPORAL_FIELD_NAME,
            "WITH p, [1, {a: 1}][p.n] AS m RETURN toString(m)" to FailCode.DRIVINE_NOT_HELD,
            // A field of a map of fields alone read past its range, and a day past its month's or its year's last, as Neo4j 2026.11.0
            // failed each (#885): where Postgres and Oracle carried it into the next field, gave null or failed with their own error.
            "RETURN localtime({hour: 23 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localtime({hour: -p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localtime({hour: 1, minute: 59 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN time({hour: 1, minute: 0, second: 59 + p.n, timezone: '+01:00'})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localdatetime({year: 2021, month: 4, day: 15, hour: -p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN datetime({year: 2021, month: 12 + p.n, day: 1})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2020, month: 1, day: 31 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, month: 4, day: 30 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2020 + p.n, month: 2, day: 29})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN localdatetime({year: 2021, month: 1 + p.n, day: 31, hour: 10})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, week: 53 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, week: 1, dayOfWeek: 7 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, ordinalDay: 365 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2020 + p.n, ordinalDay: 366})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, quarter: 4 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, quarter: 1, dayOfQuarter: 92 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({date: date('2021-04-15'), day: 30 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
        )

        /**
         * Each statement whose test of a kind only the row tells is gathered and raised once, before the statement writes
         * (KIND_ONLY_THE_ROW_TELLS), and the code Neo4j failed it with: the gathered raise carries 22G03>22N01, the code of the
         * operators, conditions, indexes and keys among them, whichever test held, so these carry it too, until the raise gives
         * each test's own (FailureSites).
         */
        internal val gathered = listOf(
            "RETURN p.d.foo" to FailCode.TEMPORAL_FIELD_NAME,
            "RETURN p.d.hour" to FailCode.INVALID_VALUE,
            "WITH p, [p.d, 1][p.n - 1] AS x RETURN x.timezone" to FailCode.TEMPORAL_FIELD_NAME,
            "RETURN abs(p.name)" to FailCode.ARGUMENT_TYPE,
            "RETURN head(p.n)" to FailCode.ARGUMENT_TYPE,
            "RETURN toInteger(p.xs)" to FailCode.ARGUMENT_TYPE,
            "RETURN toBoolean(p.f)" to FailCode.ARGUMENT_TYPE,
            "RETURN date(p.n)" to FailCode.TEMPORAL_CALL,
            "RETURN date(p.flag)" to FailCode.TEMPORAL_CALL,
        )

        /**
         * Each statement SQLite fails in one of the module's host functions, and the code Neo4j failed it with: the functions raise
         * their message alone yet, the other half of the change's first phase (host.yaml's "The fail channel's code").
         */
        internal val pending = listOf(
            "RETURN toInteger(p.big)" to FailCode.NUMBER_RANGE,
            "RETURN p.n + 9223372036854775807" to FailCode.ARITHMETIC_OVERFLOW,
            "RETURN p.dur * (p.f / 0.0 * 0.0)" to FailCode.DURATION_OVERFLOW,
            "RETURN p.n / 0" to FailCode.DIVISION_BY_ZERO,
        )

        /** Each statement that writes, and the code Neo4j failed it with. */
        internal val writes = listOf(
            "MERGE (:Q {k: null})" to FailCode.MERGE_NULL,
            "MATCH (p:P {id: 1}) MERGE (:Q {k: p.none})" to FailCode.MERGE_NULL,
            "MATCH (n:P {id: 1}) SET n.x = [n.n, 'a']" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) SET n.x = [n.n, null]" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [1, {a: n.n}][n.n] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [1, {a: 1}][n.n - 1] AS v SET n = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) DELETE n" to FailCode.DELETE_CONNECTED,
            "MATCH (n:P {id: 2}) DETACH DELETE n RETURN n.name" to FailCode.DELETED_ENTITY,
            "MATCH (n:P {id: 2}) WHERE 1 = 1 DETACH DELETE n RETURN toString(n)" to FailCode.DELETED_ENTITY,
            "MATCH (:P {id: 1})-[r:R]->() DELETE r RETURN r.w" to FailCode.DELETED_ENTITY,
        )

        /** [statement] over the seed's node [id], in a statement that writes. */
        internal fun written(statement: String, id: Int = 1) = "MATCH (p:P {id: $id}) SET p.t = 1 $statement"
    }
}
