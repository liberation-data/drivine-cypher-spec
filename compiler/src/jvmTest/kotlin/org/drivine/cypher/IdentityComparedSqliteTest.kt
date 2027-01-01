package org.drivine.cypher

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.cypher.spec.CypherSpec
import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * liberation-data/drivine-cypher-spec#931: Neo4j compares, keeps once, groups and orders a node or a relationship by its identity,
 * not its properties. A value the statement builds holds each node or relationship as its token (`Value.Held`), in its one text,
 * so every list operation keeps each item's identity with it: tail(), reverse(), a slice, `+`, an index, a comprehension, a
 * quantifier, reduce(), an UNWIND and collect(). It compares, keys, groups and orders as JSON does, a token by its kind and its id,
 * beside numbers keyed by their values as alone; and the value a caller is given is the nodes' properties, read at the end.
 */
class IdentityComparedSqliteTest {

    private val compilers = listOf(SqliteCypherCompiler("g"), PostgresCypherCompiler("g"), OracleCypherCompiler("g"))
    private val json = ObjectMapper()

    private fun value(node: JsonNode): Any? = when {
        node.isNull -> null
        node.isIntegralNumber -> node.longValue()
        node.isNumber -> node.doubleValue()
        node.isTextual -> node.asText()
        node.isArray -> node.map { value(it) }
        else -> json.treeToValue(node, Any::class.java)
    }

    private fun rows(table: List<List<String>>): List<Any?> = table.map { row -> row.map { value(json.readTree(it)) }.let { if (it.size == 1) it[0] else it } }

    private val nodes = "CREATE (:A {name: 'x'}), (:A {name: 'x'}), (:A {name: 'x'})"
    private val pair = "MATCH (n:A), (m:A) WHERE id(n) < id(m)"

    @Test
    fun `the spec's cases of nodes, relationships and paths of equal properties give Neo4j 2026_11's rows on SQLite`() {
        val names = setOf(
            "Nodes with equal properties, compared, kept once and grouped by their identity",
            "Relationships and paths with equal properties, compared, kept once and grouped by their identity",
            "Nodes ordered by their identity", "Relationships ordered by their identity",
            "Nodes and relationships compared by <, <=, > and >= by their ids",
        )
        val spec = CypherSpec.load("writes.yaml").let { it.copy(cases = it.cases.filter { case -> case.name in names }) }
        assertEquals(names, spec.cases.map { it.name }.toSet())
        var steps = 0
        spec.cases.forEach { case ->
            SqliteStore().use { store ->
                spec.copy(cases = listOf(case)).tests("sqlite", before = {}) { step -> steps++; rows(store.table(step.cypher, step.parameters)) }.forEach { it.executable.execute() }
            }
        }
        assertTrue(steps >= 100, "$steps")
    }

    @Test
    fun `a form that built a node's properties into a value keeps its identity now, compared, kept once, grouped and put together by UNION`() {
        val forms = listOf("coalesce(%s, [%s])", "%s {.*, s: %s}", "coalesce([%s], [%s])", "[x IN [1] | %s]", "CASE WHEN true THEN %s END", "{a: [%s, 1]}")
        SqliteStore().use { store ->
            store.run(nodes)
            forms.forEach { form ->
                val (a, b) = form.replace("%s", "n") to form.replace("%s", "m")
                listOf(
                    "$pair RETURN $a = $b" to List(3) { false }, "$pair RETURN $a <> $b" to List(3) { true }, "$pair RETURN $a IN [$b]" to List(3) { false },
                    "MATCH (n:A) WITH n, n AS m RETURN $a = $b" to List(3) { true },
                    "MATCH (n:A) RETURN count(DISTINCT $a)" to listOf(3L), "MATCH (n:A) RETURN size(collect(DISTINCT $a))" to listOf(3L),
                    "MATCH (n:A) WITH DISTINCT $a AS r RETURN count(*)" to listOf(3L), "MATCH (n:A) WITH $a AS k, count(*) AS c RETURN c" to List(3) { 1L },
                    "MATCH (n:A) CALL (n) { RETURN $a AS r UNION RETURN $a AS r } RETURN count(*)" to listOf(3L),
                ).forEach { (cypher, expected) ->
                    compilers.forEach { it.compile(cypher) }
                    assertEquals(expected, rows(store.table(cypher)), cypher)
                }
            }
            listOf(
                "$pair RETURN coalesce(n, n) = m" to List(3) { false }, "$pair RETURN [coalesce(n, n)] = [m]" to List(3) { false },
                "MATCH (n:A) WITH n, n AS m RETURN coalesce(n, n) = m, m IN [coalesce(n, n)]" to List(3) { listOf(true, true) },
                "$pair RETURN CASE coalesce(n, n) WHEN coalesce(m, m) THEN 1 ELSE 0 END" to List(3) { 0L },
                "MATCH (n:A) RETURN n AS r UNION MATCH (n:A) RETURN coalesce(n, n) AS r" to List(3) { mapOf("name" to "x") },
                "MATCH (n:A) RETURN COUNT { RETURN n AS r UNION RETURN coalesce(n, n) AS r }" to List(3) { 1L },
                // What the caller is given is the node's properties, at any depth.
                "MATCH (n:A) WITH n LIMIT 1 RETURN [n, 1], {a: n, b: [n]}, coalesce(n, 1), [x IN [n] | [x]]" to
                    listOf(listOf(listOf(mapOf("name" to "x"), 1L), mapOf("a" to mapOf("name" to "x"), "b" to listOf(mapOf("name" to "x"))), mapOf("name" to "x"), listOf(listOf(mapOf("name" to "x"))))),
                // A property of an item that may be a node is the node's.
                "MATCH (n:A) WITH n LIMIT 1 UNWIND [n, {name: 'y'}, 1] AS x RETURN x.name" to listOf("x", "y", null),
                "MATCH (n:A) WITH n LIMIT 1 WITH {a: n} AS m WITH m, m.a AS x RETURN m.a.name, keys(m.a), properties(m.a), x {.*}" to listOf(listOf("x", listOf("name"), mapOf("name" to "x"), mapOf("name" to "x"))),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `a map the user writes is no token, whatever its keys, and the node it is beside is no map`() {
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                // liberation-data/drivine-cypher-spec#954: a key that begins with a space or with $ is the user's own.
                "MATCH (n:A) RETURN [n] = [{` node`: id(n)}], [n] = [{`\$n`: id(n)}], n = {`\$n`: id(n)}, {a: n} = {a: {`\$n`: id(n)}}" to List(3) { listOf(false, false, false, false) },
                "MATCH (n:A) UNWIND [n, {`\$n`: id(n)}] AS x RETURN count(DISTINCT x)" to listOf(6L),
                "MATCH (n:A) RETURN [n, {`\$n`: 1}][1]" to List(3) { mapOf("\$\$n" to 1) },
                "MATCH (n:A) RETURN [n] = [{name: 'x'}], n IN [{name: 'x'}]" to List(3) { listOf(false, false) },
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `tail(), reverse(), a slice and an item of relationships(p), nodes(p) or collect(n) keep each one's identity, so two of equal properties stay apart`() {
        // Two paths alike but for their ids: each relationship and each node has the properties of every other of its kind.
        val graph = "CREATE (s:S), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'}), (s)-[:R {w: 1}]->(:A {name: 'x'})-[:R {w: 1}]->(:A {name: 'x'})"
        val paths = "MATCH p = (:S)-[:R*2]->()"
        val pairs = "MATCH p = (:S)-[:R*2]->(), q = (:S)-[:R*2]->() WHERE id(last(nodes(p))) < id(last(nodes(q)))"
        val collected = "MATCH (s:S)-[:R]->(a)-[:R]->(b) WITH a ORDER BY id(a) WITH collect(a) AS l"
        val forms = listOf(
            "tail(relationships(p))", "relationships(p)[1..]", "relationships(p)[-1..]", "reverse(relationships(p))", "relationships(p)[1]", "relationships(p)[-1]",
            "last(relationships(p))", "head(tail(relationships(p)))", "tail(nodes(p))", "nodes(p)[1..]", "nodes(p)[1..3]", "reverse(nodes(p))", "nodes(p)[-1]",
            "nodes(p)[1]", "last(nodes(p))",
        )
        forms.forEach { form ->
            listOf(
                "$paths WITH $form AS k, count(*) AS c RETURN k, c", "$paths RETURN DISTINCT $form AS k", "$paths RETURN count(DISTINCT $form)",
                "$pairs RETURN ${form} = ${form.replace("(p)", "(q)")}", "$paths RETURN toString($form)",
                "$paths RETURN $form AS k UNION MATCH p = (:S)-[:R*2]->() RETURN $form AS k",
            ).forEach { cypher -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        }
        SqliteStore().use { store ->
            store.run(graph)
            forms.forEach { form ->
                listOf(
                    "$paths WITH $form AS k, count(*) AS c RETURN c" to listOf(1L, 1L), "$paths WITH DISTINCT $form AS k RETURN count(*)" to listOf(2L),
                    "$paths RETURN count(DISTINCT $form)" to listOf(2L), "$pairs RETURN ${form} = ${form.replace("(p)", "(q)")}" to listOf(false),
                    "$paths RETURN $form = $form" to listOf(true, true),
                    "$paths RETURN $form AS k UNION MATCH p = (:S)-[:R*2]->() RETURN $form AS k" to null,
                ).forEach { (cypher, expected) -> rows(store.table(cypher)).let { got -> if (expected == null) assertEquals(2, got.size, cypher) else assertEquals(expected, got, cypher) } }
            }
            listOf(
                // As Neo4j 2026.11.0 writes a list of relationships or nodes, by type or labels (#899).
                "$paths RETURN toString(tail(relationships(p))), toString(relationships(p)[1..]), toString(reverse(relationships(p))), toString(relationships(p)[0])" to
                    List(2) { listOf("[[:R]]", "[[:R]]", "[[:R], [:R]]", "[:R]") },
                "$paths RETURN toString(tail(nodes(p))), toString(nodes(p)[0..1]), toString(nodes(p)[-1])" to List(2) { listOf("[(:A), (:A)]", "[(:S)]", "(:A)") },
                "$collected RETURN toString(tail(l)), toString(l[0..1]), toString(l[1])" to listOf(listOf("[(:A)]", "[(:A)]", "(:A)")),
                "$collected RETURN [tail(l) = l[1..], tail(l) = l[0..1], reverse(l)[0] = l[1], reverse(l) = l, reverse(reverse(l)) = l, l[0] = l[1]]" to
                    listOf(listOf(true, false, true, false, true, false)),
                "$collected UNWIND [0, 1] AS i RETURN count(DISTINCT l[i..]), count(DISTINCT tail(l)), count(DISTINCT l[i])" to listOf(listOf(2L, 1L, 2L)),
                "$paths RETURN count(DISTINCT head(tail(nodes(p)))), count(DISTINCT head(tail(nodes(p))).name)" to listOf(listOf(2L, 1L)),
                "MATCH p = (:S) RETURN tail(nodes(p)), tail(relationships(p)), nodes(p)[1..]" to listOf(listOf(emptyList<Any>(), emptyList<Any>(), emptyList<Any>())),
                "OPTIONAL MATCH p = (:Zed) RETURN tail(nodes(p)), reverse(relationships(p)), nodes(p)[1..]" to listOf(listOf(null, null, null)),
                "$paths WITH tail(relationships(p)) AS k RETURN [x IN k | x.w]" to List(2) { listOf(1L) },
                "$paths WITH relationships(p) + tail(relationships(p)) AS k, count(*) AS c RETURN c" to listOf(1L, 1L),
                "$paths RETURN count(DISTINCT reverse(tail(relationships(p)))), count(DISTINCT tail(nodes(p))[0..1])" to listOf(listOf(2L, 2L)),
                // Collected, each list is one by its identity, and an item of the collected list the list it was.
                "$paths WITH tail(relationships(p)) AS v WITH collect(v) AS vs RETURN [vs[0] = vs[1], vs[0] = vs[0], vs[1] IN vs]" to listOf(listOf(false, true, true)),
                "$paths WITH collect(tail(nodes(p))) AS vs UNWIND vs AS v RETURN count(DISTINCT v)" to listOf(2L),
                "$paths UNWIND [tail(relationships(p)), relationships(p)] AS t WITH DISTINCT t RETURN count(*)" to listOf(4L),
                "$paths UNWIND [tail(nodes(p)), nodes(p)[1..]] AS t RETURN count(DISTINCT t)" to listOf(2L),
                "MATCH p = (:S)-[:R*2]->() MATCH q = (:S)-[:R*2]->() RETURN count(CASE WHEN last(relationships(p)) IN tail(relationships(q)) THEN 1 END)" to listOf(2L),
                "MATCH p = (:S)-[:R*2]->() MATCH q = (:S)-[:R*2]->() RETURN count(CASE WHEN head(relationships(p)) IN tail(relationships(q)) THEN 1 END)" to listOf(0L),
                "$paths WITH p ORDER BY tail(nodes(p)) WITH collect(id(nodes(p)[1])) AS ids RETURN ids[0] < ids[1]" to listOf(true),
                "$paths WITH p ORDER BY nodes(p)[1..] DESC WITH collect(id(nodes(p)[1])) AS ids RETURN ids[0] > ids[1]" to listOf(true),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `openCypher's TCK Quantifier1 to Quantifier4, scenario 9, group by tail(relationships(p)) and give the TCK's rows on SQLite`() {
        val graph = """
            CREATE (s1:SRelationships), (s2:SNodes)
            CREATE (a:A {name: 'a'}), (b:B {name: 'b'})
            CREATE (aa:A {name: 'a'}), (ab:B {name: 'b'}), (ba:A {name: 'a'}), (bb:B {name: 'b'})
            CREATE (aaa:A {name: 'a'}), (aab:B {name: 'b'}), (aba:A {name: 'a'}), (abb:B {name: 'b'}),
                   (baa:A {name: 'a'}), (bab:B {name: 'b'}), (bba:A {name: 'a'}), (bbb:B {name: 'b'})
            CREATE (s1)-[:I]->(s2), (s2)-[:RA {name: 'a'}]->(a), (s2)-[:RB {name: 'b'}]->(b)
            CREATE (a)-[:RA {name: 'a'}]->(aa), (a)-[:RB {name: 'b'}]->(ab), (b)-[:RA {name: 'a'}]->(ba), (b)-[:RB {name: 'b'}]->(bb)
            CREATE (aa)-[:RA {name: 'a'}]->(aaa), (aa)-[:RB {name: 'b'}]->(aab), (ab)-[:RA {name: 'a'}]->(aba), (ab)-[:RB {name: 'b'}]->(abb),
                   (ba)-[:RA {name: 'a'}]->(baa), (ba)-[:RB {name: 'b'}]->(bab), (bb)-[:RA {name: 'a'}]->(bba), (bb)-[:RB {name: 'b'}]->(bbb)
        """.trimIndent()
        // The TCK's table: each list of relationships by the names of its relationships, and each quantifier's result.
        val lists = listOf("", "a", "aa", "aaa", "aab", "ab", "aba", "abb", "b", "ba", "baa", "bab", "bb", "bba", "bbb")
        val quantifiers = mapOf(
            "none" to { names: String -> 'a' !in names }, "single" to { names: String -> names.count { it == 'a' } == 1 },
            "any" to { names: String -> 'a' in names }, "all" to { names: String -> names.all { it == 'a' } },
        )
        quantifiers.forEach { (quantifier, result) ->
            val cypher = "MATCH p = (:SRelationships)-[*0..4]->(x) WITH tail(relationships(p)) AS relationships, COUNT(*) AS c " +
                "RETURN relationships, $quantifier(x IN relationships WHERE x.name = 'a') AS result"
            compilers.forEach { compiler -> compiler.compile(cypher) }
            SqliteStore().use { store ->
                store.run(graph)
                val got = rows(store.table(cypher)).map { row ->
                    row as List<*>
                    (row[0] as List<*>).joinToString("") { (it as Map<*, *>)["name"] as String } to row[1]
                }.sortedBy { it.first }
                assertEquals(lists.map { it to result(it) }, got, quantifier)
            }
        }
    }

    @Test
    fun `an item unwound keeps its own identity row by row, a number never read as the node of that id, and a value that is no list is its item`() {
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                // k is m's id: a row that is a number is the number, compared, kept once and written as one, not the node of that id.
                "$pair WITH n, m, id(m) AS k UNWIND [n, k] AS x RETURN [count(CASE WHEN x = m THEN 1 END), count(CASE WHEN x IN [m] THEN 1 END), " +
                    "count(CASE WHEN x = n THEN 1 END), count(CASE WHEN x = k THEN 1 END), count(CASE WHEN toString(x) = toString(k) THEN 1 END)]" to listOf(listOf(0L, 0L, 3L, 3L, 3L)),
                "$pair WITH n, m, id(m) AS k UNWIND [n, k, m] AS x RETURN count(DISTINCT x)" to listOf(5L),
                "$pair WITH n, m, id(m) AS k UNWIND [n, k, m] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(5L),
                "MATCH (n:A) UNWIND [[n], [id(n)]] AS x WITH DISTINCT x RETURN count(*)" to listOf(6L),
                "$pair WITH n, m, id(m) AS k UNWIND [[n], [k]] AS x RETURN count(CASE WHEN x = [m] THEN 1 END), count(CASE WHEN x = [k] THEN 1 END)" to listOf(listOf(0L, 3L)),
                // A value that is no list is one row, itself, and keeps its identity so: a map that holds a node, or the node.
                "MATCH (n:A) UNWIND {a: n} AS x RETURN x = {a: n}" to List(3) { true },
                "$pair UNWIND {a: n} AS x RETURN x = {a: m}" to List(3) { false },
                "MATCH (n:A) UNWIND n AS x RETURN count(DISTINCT x)" to listOf(3L),
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN n ELSE [n] END AS x RETURN count(DISTINCT x)" to listOf(3L),
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN {a: n} ELSE [n] END AS x WITH DISTINCT x RETURN count(*)" to listOf(3L),
                "MATCH (n:A) UNWIND CASE WHEN n.name = 'x' THEN {a: n} ELSE [n] END AS x WITH x, count(*) AS c RETURN c" to List(3) { 1L },
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `collect() of an item that keeps its identity leaves a null out with its token, so each item stays at its place`() {
        val starts = "MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS ns"
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                "$starts UNWIND [null, ns[0], 1, null, ns[1]] AS y WITH ns, collect(y) AS c RETURN [c[0] = ns[0], c[1] = 1, c[2] = ns[1], c[2] = 1, size(c)]" to
                    listOf(listOf(true, true, true, false, 3L)),
                "$starts UNWIND [x IN [null, ns[0], 1, null, ns[1]] | [x]] AS y WITH ns, collect(y[0]) AS c RETURN [c[0] = ns[0], c[2] = ns[1], size(c)]" to listOf(listOf(true, true, 3L)),
                "$starts UNWIND [ns[0], null, ns[1], 1, ns[0]] AS y WITH ns, collect(DISTINCT y) AS c RETURN [c[0] = ns[0], c[1] = ns[1], c[2] = 1, size(c)]" to
                    listOf(listOf(true, true, true, 3L)),
                "$starts UNWIND [0, 1, 2] AS k WITH ns, k ORDER BY k WITH ns, collect([null, ns[1], ns[0]][k]) AS c RETURN [c[0] = ns[1], c[1] = ns[0], size(c)]" to
                    listOf(listOf(true, true, 2L)),
                // A pattern comprehension gathers each node with its own identity.
                "MATCH (n:A) WITH n LIMIT 1 MATCH (m:A) WHERE m <> n CREATE (n)-[:P]->(m) WITH DISTINCT n RETURN size([(n)-->(m) | [m, 1]]), " +
                    "size([(n)-->(m) | [m, 1]][0] + [(n)-->(m) | [m, 1]][1]), [(n)-->(m) | [m, 1]][0] = [(n)-->(m) | [m, 1]][1]" to listOf(listOf(2L, 4L, false)),
            ).forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
    }

    @Test
    fun `an unwound item reads its list's carrier worked out once for the row, so its SQL grows by each operation's own, not by every read of the item`() {
        val starts = "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids"
        // The probe's t1, which Oracle hung on at v0.69.0, with fewer and more operations: each added + or slice costs about the same.
        val lists = listOf("ns[0..1] + ids[0..1]", "ns[0..1] + ids[0..1] + ns[1..]", "ns[0..1] + ids[0..1] + ns[1..] + ids[1..]", "ns[0..1] + ids[0..1] + ns[1..] + ids[1..] + ns")
        val forms = listOf<(String) -> String>({ "$starts WITH $it AS l UNWIND tail(l) AS x RETURN count(DISTINCT x)" }, { "$starts UNWIND tail($it) AS x RETURN count(DISTINCT x)" })
        compilers.forEach { compiler ->
            forms.forEach { form ->
                val sizes = lists.map { compiler.compile(form(it)).sql.length }
                val steps = sizes.zipWithNext { a, b -> b - a }
                // Linear in the operations: no step past twice the least of them, nor the whole past a bound.
                assertTrue(steps.all { it < 2 * steps.min() + 2_000 } && sizes.last() < 60_000, "${compiler::class.simpleName}: ${form("l")}: $sizes")
            }
        }
        SqliteStore().use { store ->
            store.run("CREATE (:Start {name: 'x'}), (:Start {name: 'x'})")
            assertEquals(listOf(3L), rows(store.table(forms[0](lists[2]))))
            assertEquals(listOf(3L), rows(store.table(forms[1](lists[2]))))
        }
    }

    @Test
    fun `each operation on a value that holds tokens, chained deeper, grows the compiled SQL by about its own size each time, on every store`() {
        val starts = "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids"
        val operations = linkedMapOf<String, (String) -> String>(
            "slice" to { "($it)[0..]" }, "+" to { "$it + [1]" }, "+ nodes" to { "ns + $it" }, "tail" to { "tail($it)" }, "reverse" to { "reverse($it)" },
            "comprehension" to { "[y IN $it | y]" }, "filtered" to { "[y IN $it WHERE y IS NOT NULL]" }, "index" to { "[$it, [1]][0]" },
            "reduce" to { "reduce(a = [], y IN $it | a + [y])" }, "collected" to { "[(m:Start)-->() | $it][0]" },
            "quantified" to { "[y IN $it WHERE any(z IN ns + [y] WHERE z = y)]" },
        )
        // Each operation alone, and all of them in turn, from either end of the list.
        val chains = operations.map { (name, op) -> name to List(5) { op } } +
            listOf("mixed" to operations.values.toList().take(5), "mixed, reversed" to operations.values.toList().takeLast(5).reversed())
        val consumers = listOf<(String) -> String>(
            { "$starts UNWIND $it AS x RETURN count(DISTINCT x)" },
            { "$starts WITH $it AS l UNWIND l AS x RETURN count(DISTINCT x)" },
            { "$starts RETURN size($it)" },
            { "$starts RETURN $it" },
            { "$starts UNWIND [1, 2] AS k WITH collect($it) AS c UNWIND c[0] AS x RETURN count(DISTINCT x)" },
        )
        val wrong = mutableListOf<String>()
        val largest = mutableMapOf<String, Int>()
        compilers.forEach { compiler ->
            listOf("ns", "ns + ids").forEach { base ->
                chains.forEach { (name, ops) ->
                    consumers.forEachIndexed { c, consumer ->
                        // A depth refused by name is null: a refusal is no runaway.
                        val sizes = (1..5).map { depth ->
                            runCatching { compiler.compile(consumer(ops.take(depth).fold(base) { list, op -> op(list) })).sql.length }
                                .onFailure { if (it !is CompilerException) throw it }.getOrNull()
                        }
                        sizes.filterNotNull().maxOrNull()?.let { size -> largest.merge(compiler::class.simpleName!!, size, ::maxOf) }
                        val steps = sizes.zipWithNext { a, b -> if (a != null && b != null) b - a else null }.drop(1).filterNotNull()
                        val linear = when (name) {
                            // An operation alone, after the first, adds about as much each time.
                            in operations.keys - "quantified" -> steps.isEmpty() || steps.max() <= 1.6 * steps.min() + 3_000
                            // A comprehension that compares its items within one that does reads the list twice, so it at most doubles.
                            "quantified" -> sizes.zipWithNext { a, b -> a == null || b == null || b <= 2.6 * a }.all { it }
                            else -> true
                        }
                        if (!linear || sizes.any { it != null && it > 300_000 }) wrong += "${compiler::class.simpleName}: $base, $name, consumer $c: $sizes"
                    }
                }
            }
        }
        println("IDENTITY-SIZE largest: $largest")
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
    }

    @Test
    fun `an item beside a node keys its numbers by their values, as one alone does, in a DISTINCT, a group, collect(DISTINCT …) and a UNION`() {
        // Two nodes of equal properties, so a node keyed by its properties would be one: each row of n below is one of them.
        val cases = listOf(
            "MATCH (n:Start) UNWIND [n, 1, 1.0] AS x WITH DISTINCT x RETURN count(*)" to listOf(3L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0, 0.0, -0.0] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0, 0.0, -0.0] AS x RETURN size(collect(DISTINCT x))" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 1, 1.0] AS x RETURN [count(DISTINCT x), count(DISTINCT [x]), count(DISTINCT {a: x})]" to listOf(listOf(3L, 3L, 3L)),
            "MATCH (n:Start) WITH collect(n) AS ns UNWIND [ns + [1], ns + [1.0]] AS x RETURN count(DISTINCT x)" to listOf(1L),
            "MATCH (n:Start) WITH collect(n) AS ns UNWIND [ns + [1], ns + [1.0]] AS x WITH DISTINCT x RETURN count(*)" to listOf(1L),
            "MATCH (n:Start) UNWIND [[n, 1], [n, 1.0]] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(2L),
            "MATCH (n:Start) UNWIND [n, 1] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, 1.0] AS x RETURN x" to listOf(mapOf("k" to 1), mapOf("k" to 1), 1L),
            "MATCH (n:Start) UNWIND [n, 0.0] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, -0.0] AS x RETURN x" to listOf(mapOf("k" to 1), mapOf("k" to 1), 0.0),
            "CALL { MATCH (n:Start) UNWIND [n, 1] AS x RETURN x UNION MATCH (n:Start) UNWIND [n, 1.0] AS x RETURN x } RETURN count(*)" to listOf(3L),
            // Past a double's whole range and past 2^53, as alone: 1e300, -1e300 and the greatest double apart, an integer past 2^53 apart
            // from the double nearest it, as SQLite compares them (drivine-cypher-spec#309); the greatest long one with the float 2^63, as
            // Neo4j reads a float past a long's range as that long.
            "MATCH (n:Start) UNWIND [n, 1e300, -1e300, 1.7976931348623157e308] AS x WITH DISTINCT x RETURN count(*)" to listOf(5L),
            "MATCH (n:Start) UNWIND [n, 1e200, 2e200] AS x WITH x, count(*) AS c RETURN count(*)" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 9007199254740993, 9007199254740992.0] AS x RETURN count(DISTINCT x)" to listOf(4L),
            "MATCH (n:Start) UNWIND [n, 9223372036854775807, 9.223372036854775807e18] AS x RETURN count(DISTINCT x)" to listOf(3L),
            "UNWIND [9223372036854775807, 9.223372036854775807e18] AS x RETURN count(DISTINCT x), size(collect(DISTINCT x))" to listOf(listOf(1L, 1L)),
        )
        cases.forEach { (cypher, _) -> compilers.forEach { compiler -> compiler.compile(cypher) } }
        SqliteStore().use { store ->
            store.run("CREATE (:Start {k: 1}), (:Start {k: 1})")
            cases.forEach { (cypher, expected) -> assertEquals(expected, rows(store.table(cypher)), cypher) }
        }
        // Oracle groups by no subquery (ORA-22818): an unwound item's carrier is a column of the row, which its key reads.
        val oracle = OracleCypherCompiler("g")
        listOf(
            "MATCH (n:Start) WITH collect(n) AS ns, collect(id(n)) AS ids UNWIND tail(ids + ns) AS x WITH x, count(*) AS c RETURN count(*)",
            "MATCH (n:Start) UNWIND [n, 1e200, 2e200] AS x WITH x, count(*) AS c RETURN count(*)",
            "MATCH (n:Start) UNWIND [n, 1e300, -1e300, 1.7976931348623157e308] AS x WITH DISTINCT x RETURN count(*)",
        ).forEach { cypher ->
            val sql = oracle.compile(cypher).sql
            val groupings = Regex("""(GROUP BY|PARTITION BY)[^\n]*""").findAll(sql).map { it.value }.toList()
            assertTrue(groupings.isNotEmpty() && groupings.none { "SELECT" in it.uppercase() }, "$cypher: $groupings")
        }
    }

    @Test
    fun `SQLite's number key, its operand written once, groups each value as the CASE that read it twice did, the float 2^63 with the greatest long`() {
        val suffix = ", 9.2233720368547758E18), 9223372036854775807)"
        // Each number key the compiled SQL writes, put back as #931 first wrote it: a CASE that reads its operand twice.
        val operands = mutableSetOf<String>()
        fun twice(sql: String): String {
            var out = sql
            while (true) {
                val end = out.indexOf(suffix).takeIf { it >= 0 } ?: return out
                var depth = 0
                var open = end - 1
                while (out[open] != '(' || depth > 0) { if (out[open] == ')') depth++ else if (out[open] == '(') depth--; open-- }
                val start = open - "COALESCE(NULLIF".length
                assertEquals("COALESCE(NULLIF(", out.substring(start, open + 1), sql)
                val number = out.substring(open + 1, end).also { operands += if (it == "e.value") "item" else "json" }
                out = out.substring(0, start) + "CASE WHEN $number = 9.2233720368547758E18 THEN 9223372036854775807 ELSE $number END" + out.substring(end + suffix.length)
            }
        }
        val numbers = "9.223372036854775807e18, 9223372036854775807, 9223372036854774784.0, -9223372036854775807 - 1, -9.223372036854775808e18, 0, -0.0, 0.0, 1, 1.0"
        val others = "'9223372036854775807', '9.223372036854775807e18', null, [9223372036854775807], [9.223372036854775807e18], [1], [1.0], {a: 9223372036854775807}, {a: 9.223372036854775807e18}"
        val lists = listOf("[$numbers]", "[$numbers, $others]", "[$numbers, $others, 0.0 / 0.0]")
        val forms = lists.flatMap { list ->
            listOf(
                "UNWIND $list AS x WITH x, count(*) AS c RETURN x, c", "UNWIND $list AS x WITH DISTINCT x RETURN x",
                "UNWIND $list AS x RETURN count(DISTINCT x)", "UNWIND $list AS x RETURN size(collect(DISTINCT x))",
                "UNWIND $list AS x WITH collect(x) AS l UNWIND l AS y RETURN collect(DISTINCT y)",
            )
        } + listOf(
            "MATCH (n:V) WITH n.v AS k, count(*) AS c RETURN k, c", "MATCH (n:V) WITH DISTINCT n.v AS k RETURN k",
            "MATCH (n:V) RETURN count(DISTINCT n.v)", "MATCH (n:V) RETURN size(collect(DISTINCT n.v))",
        )
        val compiler = SqliteCypherCompiler("g")
        SqliteStore().use { store ->
            // A property holds no map: the values but those, and a node with none, null.
            store.rows("UNWIND [$numbers, ${others.substringBefore(", {a:")}] AS v CREATE (:V {v: v})")
            assertEquals(listOf(listOf("17")), store.table("MATCH (n:V) RETURN count(*)"))
            forms.forEach { cypher ->
                val compiled = compiler.compile(cypher)
                val old = twice(compiled.sql)
                assertTrue(old != compiled.sql, cypher)
                if ("count(DISTINCT CASE WHEN json_type" in compiled.sql) operands += "count"
                fun rows(sql: String) = store.select(sql, compiled.parameters).map { it.toString() }.sorted()
                assertEquals(rows(old), rows(compiled.sql), cypher)
            }
            // The numbers alone: the float 2^63 and the greatest long one, -2^63 as an integer and a float one, 0 and -0.0 one, 1 and 1.0 one.
            assertEquals(listOf(listOf("5")), store.table("UNWIND [$numbers] AS x RETURN count(DISTINCT x)"))
            assertEquals(listOf(listOf("5")), store.table("UNWIND [$numbers] AS x RETURN size(collect(DISTINCT x))"))
            assertEquals(listOf(listOf("5")), store.table("UNWIND [$numbers] AS x WITH x, count(*) AS c RETURN count(*)"))
            // Each JSON value the key is read of under its callers' guard, that it is a number: never null, so COALESCE adds nothing.
            val values = listOf("9.2233720368547758E18", "9223372036854775807", "9223372036854775808", "9223372036854774784.0", "-9223372036854775808",
                "-9.2233720368547758E18", "0", "-0.0", "1", "1.0", "1e999", "-1e999", "NaN", "\"9223372036854775807\"", "null", "[1]", "{\"a\":1}")
            val keys = store.sql(
                "SELECT j, quote(COALESCE(NULLIF(j ->> '$', 9.2233720368547758E18), 9223372036854775807)), " +
                    "quote(CASE WHEN j ->> '$' = 9.2233720368547758E18 THEN 9223372036854775807 ELSE j ->> '$' END) " +
                    "FROM (${values.joinToString(" UNION ALL ") { "SELECT '$it' AS j" }}) WHERE json_type(j) IN ('integer', 'real')",
            )
            assertEquals(12, keys.size, "$keys")
            keys.forEach { (j, once, read) -> assertEquals(read, once, j) }
        }
        assertEquals(setOf("item", "json", "count"), operands)
    }

    @Test
    fun `an order by a value that may be a node sorts a map first, then nodes by their ids, past ten too, and an order by a list or a map that holds one is refused by name`() {
        // Twelve nodes, named in the order opposite to their ids: a token ordered as a map would order ids 10 to 12 by their text, before 2.
        SqliteStore().use { store ->
            store.run("UNWIND range(1, 12) AS i CREATE (:A {name: 100 - i})")
            val byId = (99 downTo 88).map { it.toLong() }
            listOf(
                "MATCH (n:A) WITH n ORDER BY coalesce(n, n) RETURN collect(n.name)" to listOf(byId),
                "MATCH (n:A) WITH n ORDER BY coalesce(n, n) DESC RETURN collect(n.name)" to listOf(byId.reversed()),
                "MATCH (n:A) WITH n ORDER BY CASE WHEN true THEN n END RETURN collect(n.name)" to listOf(byId),
                "MATCH (n:A) UNWIND [n, 1] AS x WITH x ORDER BY x WHERE x <> 1 RETURN collect(x.name)" to listOf(byId),
                // Of several kinds, as Cypher orders them: a map, the nodes, a list, a text, then null last; descending, the other way.
                "MATCH (n:A) WITH collect(n) AS ns UNWIND ns + [{a: 1}, 'a', [1], null] AS x WITH x ORDER BY x RETURN collect(coalesce(x.name, x))" to
                    listOf(listOf(mapOf("a" to 1)) + byId + listOf(listOf(1L), "a")),
                "MATCH (n:A) WITH collect(n) AS ns UNWIND ns + [{a: 1}, 'a', [1], null] AS x WITH x ORDER BY x DESC RETURN collect(coalesce(x.name, x))" to
                    listOf(listOf("a", listOf(1L)) + byId.reversed() + listOf(mapOf("a" to 1))),
                "MATCH (n:A) WITH collect(n) AS ns UNWIND ns + [{a: 1}] AS x WITH x ORDER BY x DESC LIMIT 1 RETURN x.name" to listOf(88L),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
        listOf("MATCH (n:A) RETURN n ORDER BY {a: n}", "MATCH (n:A) RETURN n ORDER BY [n, 1] DESC", "MATCH (n:A) WITH n {.*, s: n} AS m ORDER BY m RETURN m",
            "MATCH (n:A) UNWIND [[n], [1]] AS x RETURN x ORDER BY x", "MATCH (n:A) RETURN n ORDER BY reduce(a = [], x IN [n] | a + [x])",
            // reduce() may hold one at any depth.
            "MATCH (n:A) RETURN n ORDER BY reduce(a = null, x IN [n] | x)").forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message!!.startsWith("An order by a list or a map that holds a node or a relationship is not compiled to SQL yet"), "${compiler::class.simpleName}: $cypher: $failure")
            }
        }
    }

    @Test
    fun `less than of two values that may each hold a node is refused by name, and of one beside a value that holds none is Neo4j's`() {
        listOf(
            "$pair RETURN [1, n] < [1, m]", "$pair RETURN {a: n} >= {a: m}", "$pair RETURN coalesce(n, n) < m", "$pair RETURN [n] <= [m, 1]",
            "MATCH (n:A) WITH n, n AS m RETURN [n, 1] < [m, 2]", "$pair UNWIND [n, 1] AS x UNWIND [m, 2] AS y RETURN x < y",
            "$pair RETURN reduce(a = null, x IN [n] | x) < reduce(a = null, x IN [m] | x)",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message!!.startsWith("<, <=, > or >= of two values that may hold a node or a relationship among others is not compiled"), "${compiler::class.simpleName}: $cypher: $failure")
            }
        }
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                // A list is less than another it starts with, whatever it holds; a node beside a value of another kind is not ordered.
                "$pair WITH n, m LIMIT 1 RETURN [n] < [], [] < [n], [n] < [1], [n] < 1, coalesce(n, n) < 1, n < 1, [n, 1] < [2], [n] < [{name: 'x'}]" to
                    listOf(listOf(false, true, null, null, null, null, null, null)),
                // Two nodes, two lists of them alone, as before.
                "$pair WITH n, m LIMIT 1 RETURN n < m, [n] < [m], head([n]) < last([m])" to listOf(listOf(true, true, true)),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
    }

    @Test
    fun `reduce() over a list of nodes alone holds each by its token, so what it gives compares, keeps once, groups and reads as the node`() {
        val single = "reduce(a = null, x IN [n] | x)"
        SqliteStore().use { store ->
            store.run(nodes)
            listOf(
                "$pair RETURN $single = ${single.replace("[n]", "[m]")}, $single IN [${single.replace("[n]", "[m]")}], $single = m, [$single] = [m]" to List(3) { listOf(false, false, false, false) },
                "MATCH (n:A) WITH n, $single AS r RETURN r = n, r IN [n], r.name, labels(r), toString(r)" to List(3) { listOf(true, true, "x", listOf("A"), "(:A)") },
                "MATCH (n:A) RETURN count(DISTINCT $single), size(collect(DISTINCT $single))" to listOf(listOf(3L, 3L)),
                "MATCH (n:A) WITH DISTINCT $single AS r RETURN count(*)" to listOf(3L),
                "MATCH (n:A) WITH $single AS r, count(*) AS c RETURN c" to List(3) { 1L },
                "MATCH (n:A) RETURN $single AS r UNION MATCH (n:A) RETURN n AS r" to List(3) { mapOf("name" to "x") },
                "MATCH (n:A) WITH collect(n) AS l UNWIND reduce(a = [], x IN l | a + [x]) AS y RETURN count(DISTINCT y)" to listOf(3L),
                "MATCH (n:A) WITH n ORDER BY id(n) WITH collect(n) AS l RETURN reduce(a = null, x IN l | x) = l[2], reduce(a = null, x IN l | x) = l[1]" to listOf(listOf(true, false)),
                // What it gives is the nodes' properties, at each depth it may hold one at: never a token.
                "MATCH (n:A) WITH collect(n) AS l RETURN reduce(a = [], x IN l | a + [[x, [x]]])" to
                    listOf(List(3) { listOf(mapOf("name" to "x"), listOf(mapOf("name" to "x"))) }),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
        // A step that nests what it gathers ever deeper holds a node past the depth known: refused by name, where it gave the token.
        listOf(
            "MATCH (n:A) WITH collect(n) AS l RETURN reduce(a = [], x IN l | [a, x])", "MATCH (n:A) WITH collect(n) AS l RETURN reduce(a = null, x IN l | {a: a, b: x})",
            "MATCH (n:A) RETURN reduce(a = [[[[n]]]], x IN [1] | a)",
            // A map put on a list by `+` is an item of it: one deep enough, there, nests deeper.
            "MATCH (n:A) RETURN reduce(a = {}, x IN [{b: {c: [n]}}, [1]] | x + a)",
        ).forEach { cypher ->
            compilers.forEach { compiler ->
                val failure = runCatching { compiler.compile(cypher) }.exceptionOrNull()
                assertTrue(failure is CompilerException && failure.message!!.startsWith("reduce() that holds a node or a relationship within more than three lists or maps"), "${compiler::class.simpleName}: $cypher: $failure")
            }
        }
    }

    @Test
    fun `a key read of a map that holds a node, unwound, read from a write's row or summed onto a list, is the node, and never its token`() {
        val x = mapOf("name" to "x")
        SqliteStore().use { store ->
            store.run("CREATE (:A {name: 'x'})")
            listOf(
                // A key of an unwound item, which `JSON_TABLE` or `json_each` takes out, gave the token.
                "MATCH (n:A) WITH collect({a: n}) AS c UNWIND c AS x RETURN x.a, x.a.name" to listOf(listOf(x, "x")),
                "MATCH (n:A) WITH collect({a: n}) AS c UNWIND c AS x WITH x.a AS y RETURN y, y.name" to listOf(listOf(x, "x")),
                "MATCH (n:A) WITH collect({a: [n]}) AS c UNWIND c AS x RETURN x.a, x.a[0]" to listOf(listOf(listOf(x), x)),
                "MATCH (n:A) WITH [{a: n}, {a: 1}] AS l UNWIND l AS x RETURN x.a ORDER BY x.a" to listOf(x, 1L),
                "MATCH (n:A) WITH collect({a: n}) AS c UNWIND c AS x RETURN DISTINCT x.a" to listOf(x),
                "MATCH (n:A) WITH collect({a: n}) AS c UNWIND c AS x RETURN collect(x.a)" to listOf(listOf(x)),
                // A key named as a temporal value's field is read as one of a map's.
                "MATCH (n:A) WITH collect({year: n}) AS c UNWIND c AS x RETURN x.year, x.year.name" to listOf(listOf(x, "x")),
                // A key of a map a statement that writes holds in its row.
                "MATCH (n:A) WITH n, {a: {b: n}} AS m SET n.k = 1 WITH m RETURN m.a, m.a.b, m.a.b.name" to
                    listOf(listOf(mapOf("b" to mapOf("name" to "x", "k" to 1)), mapOf("name" to "x", "k" to 1), "x")),
                // A map or a value that may be a node put on a list as an item holds it as an item does.
                "MATCH (n:A) RETURN [1] + {a: n}, {a: n} + [1], ([1] + {a: n})[1].a.name, [1] + CASE WHEN true THEN {a: n} END" to
                    listOf(listOf(listOf(1L, mapOf("a" to x + ("k" to 1))), listOf(mapOf("a" to x + ("k" to 1)), 1L), "x", listOf(1L, mapOf("a" to x + ("k" to 1))))),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
    }

    @Test
    fun `a map projection's entry of a variable named with a dollar is the user's key, and spells no token nor a temporal value's tag`() {
        SqliteStore().use { store ->
            store.run("CREATE (:C {k: 1})")
            listOf(
                "MATCH (c:C) WITH c, 1 AS `\$n` RETURN c {`\$n`}, [c {`\$n`}][0] = c, [c, c {`\$n`}][1]" to
                    listOf(listOf(mapOf("\$\$n" to 1), false, mapOf("\$\$n" to 1))),
                "MATCH (c:C) WITH c, 1 AS `\$t`, 2 AS `\$r` RETURN c {`\$t`, `\$r`, .k}" to listOf(mapOf("\$\$t" to 1, "\$\$r" to 2, "k" to 1)),
                "MATCH (c:C) WITH c, 1 AS `\$n` RETURN toString(c {`\$n`})" to listOf("{`\$n`: 1}"),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
    }

    @Test
    fun `on Oracle, a step of reduce() reads a node's property of a value of the row that holds it as its token, as of an item`() {
        // Oracle works the step out in a function given the row as JSON: its values there held no tokens, so `l[0].name` read the
        // token's own key, null, where the other stores read the node's.
        val sql = OracleCypherCompiler("g").compile("MATCH (n:A) WITH [n, 1] AS l RETURN reduce(s = '', x IN [1] | s + l[0].name)").sql
        val function = sql.substringAfter("FUNCTION ").substringBefore("\nEND;")
        // The node read by the id `l[0]` holds, bound once ([shared]); the accumulator, a text, is no longer made the properties of
        // the nodes it might hold, as it was where `l[0].name` was taken for a node's property without its identity.
        assertTrue(Regex("""nid = JSON_VALUE\(sh\d+\.v\d+, '\${'$'}\."\${'$'}n"'""").containsMatchIn(function), function)
        assertTrue("JSON_VALUE(cy_value, '\$.\"\$n\"'" !in function, function)
        SqliteStore().use { store ->
            store.run("CREATE (:A {name: 'x'})")
            assertEquals(listOf("x"), rows(store.table("MATCH (n:A) WITH [n, 1] AS l RETURN reduce(s = '', x IN [1] | s + l[0].name)")))
        }
    }

    @Test
    fun `a key given as it runs, of a value that may be a node or a relationship, reads its property, and never its token's key`() {
        // `x[k]` read the token's own key, null, where `x.name` read the node's.
        val one = "MATCH (n:A) WITH n ORDER BY id(n) LIMIT 1"
        SqliteStore().use { store ->
            store.run("CREATE (:A {name: 'x'})-[:P {w: 1}]->(:A {name: 'x'})")
            listOf(
                "$one WITH [n, 1] AS l, 'name' AS k RETURN l[0][k], [x IN l | x[k]], reduce(s = '', x IN l[0..1] | s + x[k])" to listOf(listOf("x", listOf("x", null), "x")),
                "$one WITH n, 'name' AS k UNWIND [n, {name: 'y'}] AS x RETURN x[k]" to listOf("x", "y"),
                "$one WITH n, [n, 1] AS l, 0 AS i, 'name' AS k RETURN l[i][k], l[i][k] = n.name" to listOf(listOf("x", true)),
                "$one WITH n, {a: n} AS m, 'a' AS k, 'name' AS j RETURN m[k][j], m[k] = n" to listOf(listOf("x", true)),
                "$one WITH [n, 1] AS l, 'name' AS k RETURN toString(l[0][k]), size(l[0][k])" to listOf(listOf("x", 1L)),
                // A key that begins with `$` is the node's property of that name, which it hasn't: never the token's id.
                "$one WITH [n, 1] AS l, '\$n' AS k RETURN l[0][k], {`\$n`: 5}[k]" to listOf(listOf(null, 5L)),
                "MATCH ()-[r:P]->() WITH r, 'w' AS k RETURN [r, {w: 2}][0][k], [x IN [r, {w: 2}] | x[k]]" to listOf(listOf(1L, listOf(1L, 2L))),
                // In a statement that writes, which tests the key's kind as it runs, too.
                "$one WITH n, [n, {name: 'y'}] AS l, 'name' AS k SET n.z = 1 RETURN l[0][k], l[1][k], [x IN l | x[k]]" to listOf(listOf("x", "y", listOf("x", "y"))),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
        }
    }

    @Test
    fun `SET of the properties of a value that may be a node writes the node's properties, and never its token`() {
        // `SET z += l[0]` wrote the token itself, a property `$n` holding the node's id, and no `name`.
        val one = "MATCH (n:A) WITH n ORDER BY id(n) LIMIT 1"
        SqliteStore().use { store ->
            store.run("CREATE (:A {name: 'x'})")
            listOf(
                "$one WITH [n, 1] AS l CREATE (z:Z) SET z += l[0] RETURN z.name, keys(z)" to listOf(listOf("x", listOf("name"))),
                "$one WITH {a: n} AS m CREATE (z:Z) SET z = m.a RETURN z.name, keys(z)" to listOf(listOf("x", listOf("name"))),
                "$one WITH n, [n, {name: 'y'}] AS l UNWIND l AS x CREATE (z:Z) SET z = x RETURN z.name, keys(z)" to listOf(listOf("x", listOf("name")), listOf("y", listOf("name"))),
            ).forEach { (cypher, expected) ->
                compilers.forEach { it.compile(cypher) }
                assertEquals(expected, rows(store.table(cypher)), cypher)
            }
            assertEquals(listOf(listOf("name")), rows(store.table("MATCH (z:Z) WITH DISTINCT keys(z) AS k RETURN k")))
        }
    }
}
