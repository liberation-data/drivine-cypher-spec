package org.drivine.cypher

import org.drivine.cypher.sql.Carried
import org.drivine.cypher.sql.FailCode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Each statement Neo4j 2026.11.0 failed as it ran, run on SQLite, fails with the code Neo4j gave it (liberation-data/drivine-cypher-spec#1019):
 * the store's error, as SQLite's driver gives it, carries the code [FailCode.carried] reads, where a site was given one by what Neo4j
 * gave, and Neo4j's error code for it: the code's own, or the site's where Neo4j gives it another ([neo4jOwn]).
 */
class FailCodeSqliteTest {

    @Test
    fun `each statement Neo4j fails as it runs fails on SQLite with Neo4j's code`() {
        val wrong = mutableListOf<String>()
        fun expect(statement: String, code: FailCode) = SqliteStore().use { store ->
            store.run(seed)
            val outcome = store.run(statement)
            val read = if (outcome.startsWith("fails: ")) FailCode.carried(outcome) else null
            // Neo4j's error code too: the site's own where Neo4j gives it another than its chain's, carried after the chain.
            val neo4j = neo4jOwn.entries.firstOrNull { it.key in statement }?.value ?: code.neo4j
            if (read != Carried(code, neo4j)) wrong += "$statement: ${code.code} and $neo4j wanted, ${read?.code?.code} and ${read?.neo4j} read, of $outcome"
        }
        for ((statement, code) in reads + hosted + aggregates) expect(written(statement), code)
        for ((statement, code) in writes + hostedWrites) expect(statement, code)
        for ((statement, _) in gathered) expect(written(statement), FailCode.TYPE_MISMATCH)
        for ((statement, _) in approximate) expect(written(statement), FailCode.INVALID_VALUE)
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
    fun `a zone read as the statement runs that is no offset fails as not held, where SQLite holds a zone by name`() {
        // zoneText's guard, on a store that holds zones by name (SQLite alone): a zone by name, or an offset of hours alone, that
        // a row gives is no offset the SQL reads, and fails as not compiled yet (DRIVINE_NOT_HELD) before the host reads it (#255).
        // A parameter's zone is read as the statement compiles instead, and Postgres and Oracle, which hold none, write no guard.
        val wrong = mutableListOf<String>()
        for (zone in listOf("Europe/Berlin", "+01")) SqliteStore().use { store ->
            store.run("CREATE (:Z {id: 1, zone: '$zone'})")
            val outcome = store.run("MATCH (p:Z {id: 1}) SET p.t = 1 RETURN datetime({year: 2020, timezone: p.zone})")
            val read = if (outcome.startsWith("fails: ")) FailCode.of(outcome) else null
            if (read != FailCode.DRIVINE_NOT_HELD || "is not compiled to SQL yet: $zone" !in outcome) wrong += "$zone: $read read, of $outcome"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `a map of properties two of whose values fail with different codes carries the code of the value SQLite tests first`() {
        // Neo4j 2026.11.0 fails such a map with the code of the value it meets first in its own hash order of the keys, neither
        // written nor sorted (`{b: [[1]], q: [{x: 1}]}` gives 22N01, q first), and that order moves with how the map was made: a
        // parameter's `{a: 1, y: [[1]], b: [{x: 1}]}` 22N39, the same map written or read from a row 22N01 (drivine-cypher-spec#1057).
        // No store follows it: SQLite's and Postgres's run-time test gives 22N01 where any value's first item is a map, else the
        // code of the first value that fails; Oracle's, of the first value in the text, past values that are scalars, lists of
        // scalars or maps of them; a map given, of its first value that fails, as written. Pinned here, each with Neo4j's code.
        val wrong = mutableListOf<String>()
        val row = "MATCH (n:P {id: 1}) WITH n, [%s, 0][n.n - 1] AS m SET n += m"
        val given = "MATCH (n:P {id: 1}) SET n += ${'$'}m"
        val cases = listOf(
            // The statement, its parameters, Neo4j's code and SQLite's.
            Triple(row.format("{a: [[1]], b: [{x: 1}]}"), emptyMap<String, Any?>(), FailCode.PROPERTY_LIST to FailCode.TYPE_MISMATCH),
            Triple(row.format("{b: [{x: 1}], a: [1, null]}"), emptyMap(), FailCode.PROPERTY_LIST to FailCode.TYPE_MISMATCH),
            Triple(row.format("{b: [[1]], q: [{x: 1}]}"), emptyMap(), FailCode.TYPE_MISMATCH to FailCode.TYPE_MISMATCH),
            Triple(row.format("{w: [[1]], p: [{a: 1}]}"), emptyMap(), FailCode.TYPE_MISMATCH to FailCode.TYPE_MISMATCH),
            Triple(row.format("{b: {x: 1}, a: [[1]]}"), emptyMap(), FailCode.PROPERTY_LIST to FailCode.PROPERTY_LIST),
            Triple(given, mapOf("m" to linkedMapOf("b" to listOf(listOf(1)), "a" to listOf(mapOf("x" to 1)))), FailCode.TYPE_MISMATCH to FailCode.PROPERTY_LIST),
            Triple(given, mapOf("m" to linkedMapOf("b" to listOf(mapOf("x" to 1)), "a" to listOf(1, null))), FailCode.PROPERTY_LIST to FailCode.TYPE_MISMATCH),
        )
        for ((statement, parameters, codes) in cases) SqliteStore().use { store ->
            store.run(seed)
            val outcome = store.run(statement, parameters)
            val read = if (outcome.startsWith("fails: ")) FailCode.of(outcome) else null
            if (read != codes.second) wrong += "$statement $parameters: ${codes.second.code} wanted (Neo4j's ${codes.first.code}), ${read?.code} read, of $outcome"
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `a statement over no rows fails nothing`() {
        SqliteStore().use { store ->
            store.run(seed)
            for ((statement, _) in reads + hosted + gathered + approximate) assertEquals("[]", store.run(written(statement, 999)), statement)
            for ((statement, _) in aggregates) assertEquals("[null]", store.run(written(statement, 999)), statement)
        }
    }

    companion object {
        internal val seed = "CREATE (:P {id: 1, name: 'a', n: 1, f: 1.5, flag: true, xs: [1, 2], big: '99999999999999999999', " +
            "d: date('2020-01-31'), dur: duration('P1D'), bad: '2021-02-30', pat: '['})-[:R {w: 1}]->(:P {id: 2, name: 'b'})"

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
        )

        /** Each statement SQLite fails in `drivine_fail` by name, or in one of the module's host functions, and the code Neo4j failed it with. */
        internal val hosted = listOf(
            "RETURN toInteger(p.big)" to FailCode.NUMBER_RANGE,
            "RETURN p.n + 9223372036854775807" to FailCode.ARITHMETIC_OVERFLOW,
            "RETURN p.dur * (p.f / 0.0 * 0.0)" to FailCode.DURATION_OVERFLOW,
            "RETURN duration({seconds: 9223372036854775807}) + duration({days: p.n})" to FailCode.DURATION_OVERFLOW,
            "RETURN p.n / 0" to FailCode.DIVISION_BY_ZERO,
            "RETURN p.n % 0" to FailCode.DIVISION_BY_ZERO,
            "RETURN p.n / (p.n - 1)" to FailCode.DIVISION_BY_ZERO,
            "RETURN p.dur / (p.n - 1)" to FailCode.DIVISION_BY_ZERO,
            "RETURN p.name =~ p.pat" to FailCode.INVALID_VALUE,
            "RETURN date('9999-12-31') + duration({days: p.n})" to FailCode.DRIVINE_NOT_HELD,
            "RETURN p.d + duration({years: 9000 * p.n})" to FailCode.DRIVINE_NOT_HELD,
            // Past java.time's year, ±999999999, which Neo4j's arithmetic fails too.
            "RETURN p.d + duration({days: 999999999999 * p.n})" to FailCode.ARITHMETIC_OVERFLOW,
            "RETURN datetime('2020-01-01T00:00:00Z') + duration({days: 999999999999 * p.n})" to FailCode.ARITHMETIC_OVERFLOW,
            "RETURN p.d + duration({years: 999999999 * p.n})" to FailCode.ARITHMETIC_OVERFLOW,
            // A date of the store's moved by a duration of the store's, in drivine_temporal_arithmetic.
            "RETURN p.d + p.dur * 999999999999" to FailCode.ARITHMETIC_OVERFLOW,
            // drivine_temporal's reading of a temporal value's text the statement read.
            "RETURN date(p.bad)" to FailCode.INVALID_VALUE,
            "RETURN localdatetime(p.bad + 'T10:00')" to FailCode.INVALID_VALUE,
            // A zone read as the statement runs that names no zone: Neo4j gives 22000>22N11, but SQLite's zone check
            // (zoneText) refuses it as not held before drivine_temporal reads it, as Oracle does. It flips back to
            // Neo4j's code with #1044, once the check tells a name that is no zone from one SQLite can't lower yet.
            "RETURN datetime({year: 2020, timezone: p.name})" to FailCode.DRIVINE_NOT_HELD,
        )

        /** Each statement of an aggregate, failed in a host function as [hosted] are: over no rows it gives one row, of null, as in Neo4j. */
        internal val aggregates = listOf(
            "UNWIND [p.n, p.name] AS x RETURN percentileDisc(x, 0.5)" to FailCode.ARGUMENT_TYPE,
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
         * Each statement SQLite fails in `drivine_temporal`, reading a text the compiled SQL made of a map's fields, and the code Neo4j
         * failed it with: the function can't tell such a text from one the statement read, so it carries the code of a text read,
         * 22000>22N11, approximate (host.yaml's "The fail channel's code") until a value made of fields fails such a field itself (#885).
         */
        internal val approximate = listOf(
            "RETURN localtime({hour: 23 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
            "RETURN date({year: 2021, month: 2, day: 29 + p.n})" to FailCode.TEMPORAL_FIELD_RANGE,
        )

        /** Each statement that writes, and the code Neo4j failed it with. */
        internal val writes = listOf(
            "MERGE (:Q {k: null})" to FailCode.MERGE_NULL,
            "MATCH (p:P {id: 1}) MERGE (:Q {k: p.none})" to FailCode.MERGE_NULL,
            "MATCH (n:P {id: 1}) SET n.x = [n.n, 'a']" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) SET n.x = [n.n, null]" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [1, {a: n.n}][n.n] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [1, {a: 1}][n.n - 1] AS v SET n = v" to FailCode.TYPE_MISMATCH,
            // A list no property holds read from a row: Neo4j's code is its first item's, 22N01 where that is a map, whatever
            // follows, and 22N39 for any other (drivine-cypher-spec#1057).
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[[1]], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[[1], {a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}, [1]], 0][n.n - 1] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[1, {a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[1, [1]], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [['a', {a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[null, {a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}, null], 0][n.n - 1] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[[]], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[{}], 0][n.n - 1] AS v SET n.x = v" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[date('2020-01-01'), {a: 1}], 0][n.n - 1] AS v SET n.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[date('2020-01-01'), {a: 1}], 0][n.n - 1] AS v SET n += {x: v}" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [{l: [{a: 1}]}, 0][n.n - 1] AS m SET n.x = m.l" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}, null], 0][n.n - 1] AS v CREATE (:Q {x: v})" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[[1], {a: 1}], 0][n.n - 1] AS v MERGE (q:Q {k: 1}) SET q.x = v" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}, [1]], 0][n.n - 1] AS v SET n += {x: v}" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[{a: 1}, null], 0][n.n - 1] AS v SET n += {x: v}" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [[null, {a: 1}], 0][n.n - 1] AS v SET n += {x: v}" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, {x: [[{a: 1}], 0][n.n - 1]} AS m SET n = m {.x}" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, {x: [[[1], {a: 1}], 0][n.n - 1]} AS m SET n += m {.x}" to FailCode.PROPERTY_LIST,
            // Of a map of properties, a value's own first item: a list of maps in a map the value holds is none of its lists.
            "MATCH (n:P {id: 1}) WITH n, [[1, {b: [{c: 1}]}], 0][n.n - 1] AS v SET n += {x: v}" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[1, 2], 0][n.n - 1] AS w, [[[1], {b: [{c: 1}]}], 0][n.n - 1] AS v SET n += {w: w, x: v}" to FailCode.PROPERTY_LIST,
            "MATCH (n:P {id: 1}) WITH n, [[1, 2], 0][n.n - 1] AS w, [[{a: 1}, [1]], 0][n.n - 1] AS v SET n += {w: w, x: v}" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) WITH n, [{b: [{c: 1}]}, 0][n.n - 1] AS v SET n += {x: v}" to FailCode.TYPE_MISMATCH,
            "MATCH (n:P {id: 1}) DELETE n" to FailCode.DELETE_CONNECTED,
            "MATCH (n:P {id: 2}) DETACH DELETE n RETURN n.name" to FailCode.DELETED_ENTITY,
            "MATCH (n:P {id: 2}) WHERE 1 = 1 DETACH DELETE n RETURN toString(n)" to FailCode.DELETED_ENTITY,
            "MATCH (:P {id: 1})-[r:R]->() DELETE r RETURN r.w" to FailCode.DELETED_ENTITY,
        )

        /** Each statement that writes and that SQLite fails in `drivine_fail` by name, and the code Neo4j failed it with. */
        internal val hostedWrites = listOf(
            "MATCH (n:P {id: 1}) SET n.x = n.n / 0" to FailCode.DIVISION_BY_ZERO,
            // Neo4j stores NaN: SQLite's JSON can't, so the failure is this store's.
            "MATCH (n:P {id: 1}) CREATE (:Q {v: n.f / 0.0 * 0.0})" to FailCode.DRIVINE_NOT_HELD,
            "MATCH (n:P {id: 1}) SET n.x = 0.0 / 0.0" to FailCode.DRIVINE_NOT_HELD,
        )

        /**
         * The statements whose failure Neo4j 2026.11.0 reports with another error code than its code's, beside the same chain, and
         * that code, as the host function carries it after the chain: `toInteger()` of a text past a long's range a `TypeError`, a
         * pattern Java can't read a `SemanticError`, and a temporal value's text that names no day or a time zone by no name a zone
         * has a `SyntaxError`, which `drivine_temporal` carries for a text the compiled SQL made of a map's fields too ([approximate]),
         * where Neo4j gives `ArgumentError`.
         */
        private val neo4jOwn = mapOf(
            "toInteger(p.big)" to FailCode.TO_INTEGER_RANGE,
            "=~ p.pat" to FailCode.REGEX_INVALID,
            "date(p.bad)" to FailCode.TEMPORAL_TEXT_INVALID,
            "localdatetime(p.bad + 'T10:00')" to FailCode.TEMPORAL_TEXT_INVALID,
            "localtime({hour: 23 + p.n})" to FailCode.TEMPORAL_TEXT_INVALID,
            "date({year: 2021, month: 2, day: 29 + p.n})" to FailCode.TEMPORAL_TEXT_INVALID,
        )

        /** [statement] over the seed's node [id], in a statement that writes. */
        internal fun written(statement: String, id: Int = 1) = "MATCH (p:P {id: $id}) SET p.t = 1 $statement"
    }
}
