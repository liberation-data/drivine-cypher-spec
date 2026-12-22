package org.drivine.cypher.search

import org.drivine.cypher.json.jvmDoubleText

/**
 * BM25, the score Lucene gives a text for a query, and so Neo4j's full-text index: each term's count in the text, weighed by
 * how rare the term is among the label's nodes and against the text's length, then summed (drivine4j#604). The SQL stores
 * without a text index of their own score so, so that they rank the texts as Neo4j does: counted alone, a common word
 * outweighed the word a query is about, and a long text won by holding more of everything.
 *
 * A prefix term is scored as Lucene scores a prefix query: the same [PREFIX] for every node that holds it (drivine4j#612).
 *
 * Each term's count is [TextQuery]'s, a whole word or phrase matched in the lower-cased text. Its rarity is over every node
 * of the label, and so is the average length, however a store narrows the nodes it counts.
 */
internal object Bm25 {

    /** How soon a term's count stops adding to its score: Lucene's. */
    const val K1 = 1.2

    /** How much a text's length, against the average, weighs its counts down: Lucene's. */
    const val B = 0.75

    /**
     * What a prefix term adds to the score of each node that holds it. Lucene scores a prefix query as a constant, its boost
     * of 1, beside terms it scores by BM25 without the `k1 + 1` that [score]'s carries: on [score]'s scale that is `k1 + 1`.
     * Measured on Neo4j, `kiw*` gave each node it found 1, and in `kiw* melon` 0.54 to those without "melon" beside 1 for
     * the one with it, as this gives (drivine4j#612).
     */
    const val PREFIX = K1 + 1

    /** How a store writes what [ranked] asks of it. */
    class Dialect(
        /**
         * How often a term occurs in a text, the term bound as a parameter: each time, where it is written again at once too, so
         * not taking the character after one (drivine4j#607).
         */
        val count: (text: String, term: String) -> String,
        /** Whether a term occurs in a text at all, the term bound as a parameter: cheaper than [count] where the store can tell. */
        val holds: (text: String, term: String) -> String,
        /** The natural logarithm of a number. */
        val ln: (String) -> String,
        /** A number as floating point. */
        val real: (String) -> String,
    )

    /**
     * The nodes whose text meets [query], each with its BM25 score against the best of them, so the best scores one: a
     * query of `nid`, the node's row ([ROW]) and `score`, only the nodes that score above 0. [candidates] is a query of `nid`,
     * the row, `text` and `len` for
     * the nodes of the label that may hold a scoring term, which a store narrows by an index where it has one; [label] is a
     * query of `len` for every node of the label. `text` is lower-cased, as a term is matched in it, and `len` is the length
     * in characters of the text before it was, 0 where there is none: lowering every node's text only to measure it took
     * most of the time a rare word's search did.
     *
     * Only the candidates that hold a scoring term are counted. Every node that holds a term is one of them, so the count
     * of those that hold it, each term's rarity, is a window aggregate over them, and exact. The label's count of nodes and
     * their average length are plain reads of [label], with no term matched. Then the nodes that lack a required term,
     * or hold an excluded one, are left out: they still count among those that hold the terms they do.
     *
     * drivine4j's `Bm25.ranked` up to its join back to the node table, its ranked candidates byte for byte but for the row
     * they now carry, so the library reads its projection from them and joins its node table no second time (#223); their
     * scores against the best as drivine4j's are.
     */
    fun ranked(candidates: String, label: String, query: TextQuery, sql: Dialect): String {
        val tf = query.scored.indices.map { "tf${it + 1}" }
        val df = query.scored.indices.map { "df${it + 1}" }
        val required = query.required.indices.map { "r${it + 1}" }
        val excluded = query.excluded.indices.map { "x${it + 1}" }
        val counts = query.scored.zip(tf) + query.required.zip(required) + query.excluded.zip(excluded)
        val select = (listOf(row("s"), "s.len") + counts.map { (term, name) -> "${sql.count("s.text", term)} AS $name" }).joinToString(", ")
        val counted = Query(select, Derived(candidates, "s"), listOf(query.scored.joinToString(" OR ", "(", ")") { sql.holds("s.text", it) }))
        // Each a subquery of its own, which no row is passed to, so a store works it out once. Joined beside the candidates,
        // Postgres read the label again for each candidate where it guessed there were few: 55 s for a rare word at 100,000.
        fun figure(of: String) = Query(sql.real(of), Derived(label, "l")).nested()
        val weighed = Query(
            (listOf("h.*", "${figure("COUNT(*)")} AS n", "${figure("AVG(l.len)")} AS avglen") +
                tf.zip(df).map { (t, d) -> "SUM(CASE WHEN h.$t > 0 THEN 1 ELSE 0 END) OVER () AS $d" }).joinToString(", "),
            Derived(counted.text(), "h"),
        )
        // A prefix term weighs the same for each node that holds it, as Lucene's prefix query scores it: a constant, not by how
        // often or how rare (drivine4j#612). Every other term by BM25.
        val score = query.scored.indices.joinToString("\n    + ") { i ->
            if (TextQuery.isPrefix(query.scored[i])) {
                "CASE WHEN w.${tf[i]} > 0 THEN ${jvmDoubleText(PREFIX)} ELSE 0 END"
            } else {
                score(listOf("w.${tf[i]}" to "w.${df[i]}"), "w.n", "w.len", "NULLIF(w.avglen, 0)", sql.ln)
            }
        }
        val scored = Query("${row("w")}, ${sql.real(score)} AS score", Derived(weighed.text(), "w"), required.map { "w.$it > 0" } + excluded.map { "w.$it = 0" })
        return Query("${row("b")}, b.score / MAX(b.score) OVER () AS score", Derived(scored.text(), "b"), listOf("b.score > 0")).text()
    }

    /**
     * A SQLite FTS5 index of a full-text index (liberation-data/drivine-cypher-spec#834): [side], the FTS5 table of each
     * node's [Fts5.words] by `nid` (its `rowid`); [vocab], its `fts5vocab` 'instance' table, a row for each word a node holds
     * each time it holds it; and [stats], the table whose row for [side] holds the label's count of nodes, `n`, and the total
     * of their texts' lengths, `total_len`, in characters as `len` measures them.
     */
    class Fts5Index(val side: String, val vocab: String, val stats: String)

    /**
     * [ranked]'s nodes and scores, byte for byte, where an FTS5 [index] of the label's nodes holds their words: each term's
     * count and the count of nodes that hold it are read from the index, not worked out from every node's text, which a
     * common word's search spent most of its time on (liberation-data/drivine-cypher-spec#834).
     *
     * The search's root must be the index's label alone, so that the index holds exactly the nodes [ranked] counts among:
     * - the candidates are the nodes the index finds for the whole query ([TextQuery.fts5]), its required terms held and its
     *   excluded ones not, exactly as [ranked] leaves them;
     * - a word's count in a node is the times the index holds its token for the node ([Fts5.token]), which is how often the
     *   word occurs in the text, and the nodes that hold it are the index's for the token: [ranked]'s, as the token is the word;
     * - a prefix term, which scores the same for each node that holds it, is held by the nodes the index finds for it;
     * - a phrase of different words is counted from the index's positions ([phrase]), and the nodes that hold it are those
     *   it is counted in; one that holds a word twice, which [countsByIndex] keeps a search from bringing here, is counted
     *   in the text as [ranked] counts it, but only in the nodes the index finds for it, and the nodes that hold it are those;
     * - the label's count of nodes and their average length are [Fts5Index.stats]'s, which hold them as [ranked]'s plain
     *   reads of the label do.
     *
     * [nodes] is the node table, [labelled] its rows' test for the label, [text] and [len] the lower-cased text and its
     * length as [ranked]'s candidates give them, of rows named `c`, and [bound] binds a value as a parameter.
     */
    fun rankedByIndex(nodes: String, labelled: List<String>, text: String, len: String, query: TextQuery, index: Fts5Index, bound: (Any?) -> String, sql: Dialect): String {
        // Each row names the term it comes of, `t` (0 for the whole query), and how often the node holds it there, `c`: a
        // column of each, so the statement grows with the terms, not with their square, as a column of each term in each row
        // made it: 300 words were 1.1 MB, past SQLite's 1,000,000 bytes.
        fun found(match: String, t: Int) = "SELECT rowid AS nid, $t AS t, 1 AS c FROM ${index.side} WHERE ${index.side} MATCH ${bound(match)}"
        val terms = query.scored.indices
        // A row for each time a node holds a word, each node a prefix or a phrase is found in, and each node the query finds.
        val sources = terms.map { i ->
            val words = query.scoredWords[i]
            when {
                TextQuery.isPrefix(query.scored[i]) -> found(query.scoredFts5[i], i + 1)
                words.size == 1 -> Query("doc AS nid, ${i + 1} AS t, 1 AS c", Table(index.vocab, "v"), listOf("term = ${bound(Fts5.token(words.single()))}")).text()
                counted(words) -> phrase(index.vocab, words, i + 1, bound)
                else -> found(query.scoredFts5[i], i + 1)
            }
        } + found(query.fts5, 0)
        // Every node that holds a term is a row here, so the count of those that hold it is a window over them, and exact.
        val held = Query(
            (listOf("nid") + terms.map { "SUM(CASE WHEN t = ${it + 1} THEN c ELSE 0 END) AS t${it + 1}" } + "SUM(CASE WHEN t = 0 THEN c ELSE 0 END) AS m").joinToString(", "),
            Derived(sources.joinToString("\nUNION ALL\n"), "u"),
            tail = listOf("GROUP BY nid"),
        )
        val weighed = Query(
            (listOf("g.*") + terms.map { "SUM(CASE WHEN g.t${it + 1} > 0 THEN 1 ELSE 0 END) OVER () AS df${it + 1}" }).joinToString(", "),
            Derived(held.text(), "g"),
        )
        // A word's count is the times the index holds it; a prefix, held or not; a phrase, counted in the text where it is found.
        val counts = terms.map { i ->
            val words = query.scoredWords[i]
            when {
                TextQuery.isPrefix(query.scored[i]) -> "h.t${i + 1} AS tf${i + 1}"
                words.size == 1 || counted(words) -> "h.t${i + 1} AS tf${i + 1}"
                else -> "CASE WHEN h.t${i + 1} > 0 THEN ${sql.count(text, query.scored[i])} ELSE 0 END AS tf${i + 1}"
            }
        }
        val stats = "FROM ${index.stats} WHERE object_name = ${bound(index.side)}"
        val figures = "SELECT (SELECT ${sql.real("n")} $stats) AS n, (SELECT ${sql.real("total_len")} / NULLIF(${sql.real("n")}, 0) $stats) AS avglen"
        val joined = Query(
            (listOf(row("c"), "$len AS len", "f.n", "f.avglen") + counts + terms.map { "h.df${it + 1}" }).joinToString(", "),
            Joined(Derived(weighed.text(), "h"), "JOIN $nodes c ON c.nid = h.nid", "CROSS JOIN (\n    ${figures.under()}\n) f"),
            listOf("h.m > 0") + labelled,
        )
        val score = terms.joinToString("\n    + ") { i ->
            if (TextQuery.isPrefix(query.scored[i])) {
                "CASE WHEN w.tf${i + 1} > 0 THEN ${jvmDoubleText(PREFIX)} ELSE 0 END"
            } else {
                score(listOf("w.tf${i + 1}" to "w.df${i + 1}"), "w.n", "w.len", "NULLIF(w.avglen, 0)", sql.ln)
            }
        }
        val scored = Query("${row("w")}, ${sql.real(score)} AS score", Derived(joined.text(), "w"))
        return Query("${row("b")}, b.score / MAX(b.score) OVER () AS score", Derived(scored.text(), "b"), listOf("b.score > 0")).text()
    }

    /**
     * Whether a phrase of [words] is counted by the index's positions ([phrase]): where no word comes twice. The term's
     * expression counts the occurrences that don't overlap, one after another, and the positions every place the phrase
     * starts; they are the same unless the phrase can start again inside itself, which, of whole words, takes a word it
     * holds twice ("a a", "a b a"). Such a phrase is counted in the text.
     */
    private fun counted(words: List<String>): Boolean = words.size > 1 && words.toSet().size == words.size

    /**
     * Whether the index answers [query] as the search without it does, to the last bit of each score: the one place a
     * search is given to [rankedByIndex] or not (liberation-data/drivine-cypher-spec#834). A query it doesn't answer is
     * scored without the index, the same nodes and scores by construction. It answers every query but one that meets a
     * limit of the index's that the search without it doesn't meet:
     * - a phrase that holds a word twice ([counted]): it can start again inside itself, so the places its words stand in
     *   turn aren't the occurrences its expression counts, and counted in the text it was slower than without the index
     *   ("w1 w1" over 30,000 texts, 1.7 s against 1.1 s). Fts5ScoresGateTest's phrases of a word twice, Fts5TimingTest;
     * - more than [MOST_INDEXED_WORDS] words in its scoring terms: each term is read by a `SELECT` of its own, and a phrase
     *   counted by positions by one for each of its words ([phrase]), and SQLite takes at most 500 in one `UNION ALL`
     *   (`SQLITE_MAX_COMPOUND_SELECT`); counted so, the statement grows with the words, not the terms alone. A word is
     *   counted once in each term it stands in. Fts5ScoresGateTest's very many terms and very long phrases;
     * - a word, of any sign, the index can't be asked ([Fts5.asks]): FTS5 cuts a token at [Fts5.LONGEST_TOKEN] bytes, so it
     *   holds a word of 16,384 bytes or more, in hex, cut short. Fts5ScoresGateTest's word past FTS5's longest token.
     *
     * Of SQLite's other limits, none is met here before the search without the index meets it: the statement's length is
     * linear in its scoring terms' words (140 KB at 300, against `SQLITE_MAX_SQL_LENGTH`'s million bytes), it binds about
     * one parameter a word where the search without binds two a term, and its expressions are no deeper. Its `MATCH` takes
     * any number of terms of each sign, as [TextQuery.fts5] keeps FTS5's expression tree shallow (its 256 levels). Fts5FuzzTest
     * checks that every query of its grammar, up to 600 terms, gives alike with the index and without, or is refused alike.
     */
    fun countsByIndex(query: TextQuery): Boolean = query.scoredWords.sumOf { it.size } <= MOST_INDEXED_WORDS && query.scored.indices.all { i ->
        TextQuery.isPrefix(query.scored[i]) || query.scoredWords[i].size == 1 || counted(query.scoredWords[i])
    } && (query.scoredWords + query.excludedWords).all { words -> words.all(Fts5::asks) }

    /**
     * The most words [rankedByIndex] scores, in all of the query's scoring terms: at most one `SELECT` a word and one for
     * the whole query, SQLite's 500 in one `UNION ALL`, whether the words are terms or a phrase's.
     */
    const val MOST_INDEXED_WORDS = 499

    /**
     * The rows of each node that holds the phrase of [words], each with [t], the term it is, and `c`, how often it holds it: the
     * places where its words' tokens stand in turn, from the index's positions. Each word's occurrences are keyed by where
     * the phrase would start, its offset less its place in the phrase, and a start that all of them share is an occurrence.
     */
    private fun phrase(vocab: String, words: List<String>, t: Int, bound: (Any?) -> String): String {
        val placed = words.withIndex().joinToString("\nUNION ALL\n") { (k, word) ->
            Query("doc, offset - $k AS start", Table(vocab, "v"), listOf("term = ${bound(Fts5.token(word))}")).text()
        }
        val starts = Query("doc", Derived(placed, "p"), tail = listOf("GROUP BY doc, start", "HAVING COUNT(*) = ${words.size}"))
        return Query("doc AS nid, $t AS t, COUNT(*) AS c", Derived(starts.text(), "o"), tail = listOf("GROUP BY doc")).text()
    }

    /**
     * What a search's candidates carry of each node beside its `nid`, as the [candidates] given to [ranked] select them: its row,
     * which the library reads its projection from, with no second join of its node table. On Oracle 23.26 a join of the node
     * table to a view of it on `nid` is eliminated with a filter on it, where an index over a `JSON_VALUE` of its properties
     * is made, so that a bound value crashed the server process and a literal one was dropped
     * (liberation-data/drivine-cypher-spec#223).
     */
    val ROW: List<String> = listOf("labels", "props", "stamp")

    /** `nid` and the node's [ROW] as the rows named [alias] carry them: what each query of a search's candidates selects of a node. */
    fun row(alias: String): String = (listOf("nid") + ROW).joinToString(", ") { "$alias.$it" }

    /**
     * The score of a text whose [length] is against the [average] over the label's [nodes]: for each term, its count in the
     * text and the count of the label's nodes that hold it, as SQL. [ln] is the store's natural logarithm. Lucene's weight
     * of a term's rarity, `ln(1 + (N - df + 0.5) / (df + 0.5))`, is never below 0, so a term every node holds adds nothing
     * but never takes away.
     */
    fun score(terms: List<Pair<String, String>>, nodes: String, length: String, average: String, ln: (String) -> String): String =
        terms.joinToString("\n    + ") { (count, holding) ->
            "${ln("1 + ($nodes - $holding + 0.5) / ($holding + 0.5)")} * $count * ${jvmDoubleText(K1 + 1)} / ($count + ${jvmDoubleText(K1)} * (${jvmDoubleText(1 - B)} + ${jvmDoubleText(B)} * $length / $average))"
        }
}
