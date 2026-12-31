package org.drivine.cypher.sql

/**
 * A compiled expression: the SQL that gives its value, and what kind of value it is. A Cypher value is
 * JSON on a SQL store, as a node's properties are: so a comparison is JSON's, and `'7'` is not `7`. A
 * node and a relationship are their rows' columns, so a pattern can join to them and a projection can
 * give their properties.
 */
sealed interface Value {

    /**
     * A JSON value: `jsonb`, or with [ordered] `json`, whose object keys keep the order they were written in. Where
     * the statement makes it of a [temporal] kind (a constructor, a parameter of a `java.time` type, temporal
     * arithmetic), it is that kind's tag, `{"$t", "v", "s"}` (see [org.drivine.cypher.store.ValueLayout]); where it makes it a list whose every item is of one, [items] is that
     * kind, so an item taken from it, unwound or indexed, is of it. Where it is a value the statement builds that is or holds a
     * node or a relationship, [sql] holds each as its token, `{"$n": id}` or `{"$r": id}`, and [held] says where: it is compared
     * by that, as a graph engine compares what it holds by identity, not by its properties, which are read through the token
     * where they are asked for, and where the statement returns it.
     */
    data class Json(
        val sql: String,
        val ordered: Boolean = false,
        val temporal: Temporal? = null,
        val items: Temporal? = null,
        val held: Held? = null,
        /** Where the statement makes it a list whose every item is a list of [items] of one kind, that kind: an item taken from it has it as its [items]. */
        val itemItems: Temporal? = null,
        /**
         * Where the statement makes it a map that holds, at a key, a value it makes of a temporal kind, that kind by the key: an entry
         * read from it is of it, so a zoned one sorts and compares as the moment it is (drivine4j#199). [itemEntries] is the same of
         * each item of a list whose every item is such a map, a null written aside: an item taken from it has them as its [entries].
         */
        val entries: Map<String, Temporal>? = null,
        val itemEntries: Map<String, Temporal>? = null,
        /**
         * Whether the statement makes it a list or a map that holds, at any depth, a value it makes temporal: deeper than [items]
         * and [itemItems] tell, or beside values of other kinds, as in `[l, l]` of a list `l` of them. Of an item taken from such a
         * list, of an entry read from such a map, and of a `CASE`, a `coalesce` or a `reduce` that may give one, that it may be or hold
         * one. Oracle reads the items of such a list by their places (#331, #347): see [SqlCypherCompiler.temporalElements].
         */
        val temporals: Boolean = false,
        /** Whether the statement makes it a list, and with [itemLists] a list of lists: a store may sort a list as Cypher does only then. */
        val list: Boolean = false,
        val itemLists: Boolean = false,
        /**
         * Whether the statement makes it a text or null (a text written, `toString`, a string function, a `+` of texts), and
         * with [texts] a list whose every item is: a `+` writes such a side as its own text, not as `toString` writes a float.
         */
        val text: Boolean = false,
        val texts: Boolean = false,
        /**
         * Whether it is known to hold no null in a list or a map, at any depth: a value of one kind, a property read from the
         * store, which holds none, or a list or map the statement writes or is given without one. It may itself be null. Two such
         * values compare as JSON; any other may hold a null, which makes Cypher's comparison of the two null where it is not false.
         */
        val flat: Boolean = false,
        /**
         * Where a write reads it from the row it is making, to work out what it writes, the keys it is at in that row: a
         * property of it is read from the row at those keys and the property's, as [SqlCypherCompiler.rowValue] reads it.
         */
        val rowKeys: List<String>? = null,
        /**
         * Whether it is read from an item of a list the query unwinds, an `UNWIND`'s or the rows a write carries on, and passed on
         * as it is: it reads no node's or relationship's properties, so a property of it a `RETURN` or a `WITH` gives is read as
         * [SqlCypherCompiler.itemValue] reads it.
         */
        val fromList: Boolean = false,
        /**
         * Where the statement writes it as a value of one kind, so that its kind is known when compiling, as Neo4j knows it
         * when it plans the statement: a number, a text or a truth value written, a list or a map written, a function that gives
         * a float, arithmetic of such numbers, a `CASE` of values of one such kind, an item unwound from a list written of them or the
         * variable of a quantifier, a list comprehension or a `reduce()` over one, or a variable a `WITH` binds to one. Null where the statement
         * leaves its kind open, as for a property or a parameter.
         */
        val known: Known? = null,
        /**
         * Where Neo4j types it as a list narrower than `List<Any>`, the one kind ([Items]) of its items: a list written of them, a
         * list a function such as `keys()` or `range()` gives, a list comprehension of items of one kind, `collect()` of a property, a node or a value of one kind, or a variable a `WITH`
         * binds to one. Neo4j 2026.10 refused `toString()` of such a list when it planned the statement, as the compiler did
         * (liberation-data/drivine-cypher-spec#296), until Neo4j 2026.11 gave its text (#899); what a store may sort and keep of a
         * list still reads it. Null where an item's kind is left open, as a property's, or two differ.
         */
        val itemsKnown: Items? = null,
        /**
         * Whether it may be JSON's null: a value read out of a map or a list that may hold a null, as `x.a` of `{a: null}` is, an
         * entry of a parameter, a null written, a `reduce()`, or a `CASE` that may give one of them. A key that is missing reads as
         * SQL's null, and the two compare apart, where Cypher has one null: so a projection that groups its rows or keeps them
         * distinct, and a part of a `UNION`, compares it with the two nulls read as one, and an order ties them (#500). A property
         * read from the store is never JSON's null, as a graph engine stores none, so the SQL that reads one is unchanged.
         */
        val jsonNull: Boolean = false,
        /**
         * Where the compiler makes it a temporal value's tag (see [org.drivine.cypher.store.ValueLayout]), the SQL of the tag's
         * text `v`, which reads it without taking it out of the tag again: so a value worked out of another reads that one's
         * text, and SQL nested value in value grows as the values do, not as each tag holds its text and its key worked out of it.
         */
        val tagText: String? = null,
        /** As [tagText], the SQL of the tag's sort key `s`: null where it has none, a duration's. */
        val tagKey: String? = null,
        /**
         * Where the statement works it out as it runs, a temporal value or one that may be, the SQL of it in flight: its tags with
         * their kind and text alone, `{"$t", "v"}`, no sort key. [sql] is the same value with each such tag's key added, as it
         * leaves the scalar expression it is made in, so a value written, put in a list or a map, compared as JSON, grouped or
         * returned is whole; an expression that only reads its kind and text, a sum, a field or a conversion, reads this, and a
         * comparison or an order reads the key worked out of the text where it has none (see `SqlCypherCompiler.keyOf`). Of the
         * least or greatest of such values, `min()` or `max()` of them, it is the same as [sql], the tag whole with its key: it is
         * one of them, so no list, and a `WITH` carries it whole (liberation-data/drivine-cypher-spec#888).
         */
        val inflight: String? = null,
        /**
         * Of a list the statement writes that holds a value in flight, the same list with each such item still in flight: an
         * `UNWIND` of it reads these, so an item only unwound and read, as `toString(x)` reads it, never has its key worked out;
         * one compared, sorted or stored is made whole there (see [inflight]). Nothing else reads it, and it is not carried on.
         */
        val inflightItems: String? = null,
        /**
         * Whether the compiler makes it an integer, though the statement leaves its kind open to Neo4j: an id, `id(n)` or
         * `elementId(n)`, the row's key. A store that compares other numbers by keys of their own compares it as it is, and a
         * variable a `WITH` binds to it is one too (drivine-cypher-spec#309).
         */
        val integer: Boolean = false,
        /**
         * Where a query carries it out as a column, a `WITH`'s or a row's, the SQL of the store's number keys of it, each a column
         * of its own beside it (`c1k1`, `c1k2`), read once where the value was worked out: a value read after reads them, not
         * the value's column again, which may be a property read through its text (see `SqlCypherCompiler.numberKeys`).
         */
        val keys: List<String>? = null,
        /**
         * Where a parameter gives it, or a variable a `WITH` binds to one, the kind of the value it is given: Neo4j types a
         * parameter by its value when it plans the statement, and refuses an integer, a text or a map read as a condition there
         * (liberation-data/drivine-cypher-spec#451), and an index or a key of the other kind of it, through a `WITH` and a `CALL`'s
         * `RETURN` too (#487). Unlike [known], nothing else is compiled by it.
         */
        val given: Known? = null,
        /**
         * Whether Neo4j types it as any value when it plans the statement, though the compiler knows it [temporal], so plans it as a
         * condition (liberation-data/drivine-cypher-spec#451): a `coalesce()`, a `CASE` or a list with a null written among its
         * values beside the temporal ones, an entry of a map taken from a list of maps, and what is made of such a value (an item
         * taken from such a list, a sum with a duration), at any depth. Of a list, of each item taken from it.
         */
        val anyTyped: Boolean = false,
        /**
         * Whether Neo4j types it as a truth value though it holds a value of open kind: an `AND`, an `OR` or an `XOR` whose other
         * side is a truth value written, which Neo4j plans as the value of this side, unchanged (liberation-data/drivine-cypher-spec#555).
         * What takes no truth value refuses it, as Neo4j refuses it when it plans the statement; read as a condition, it is read
         * as the row is, as a value of open kind is.
         */
        val truth: Boolean = false,
        /**
         * Whether Neo4j types it as any value when it plans the statement, where a variable holds it: a `WITH` or a `RETURN` binds
         * it to such a value (a property, `coalesce()` of one, an item of a list read from the store), or an `UNWIND` to an item of a
         * list whose items are of any kind (a parameter, a list read from the store, a list written of items of two kinds, an integer
         * and a float both numbers, or with one of any kind). Beside a truth value written, only such a variable is folded, as Neo4j
         * plans `v AND true` of `WITH n.n AS v` as v but refuses `s AND true` of `WITH size(n.l) AS s`, and `v AND true` of `UNWIND
         * [1, 2] AS v` (liberation-data/drivine-cypher-spec#555). A variable bound otherwise is compiled as before.
         */
        val planned: Boolean = false,
        /**
         * As [planned], of each item of the list it holds: a `WITH` or a `RETURN` binds it to a list whose items Neo4j types as any
         * value, as `collect(n.n)` or `[n.n]` is, and not `collect(s)` of `WITH size(n.l) AS s`, a list of integers.
         */
        val itemsPlanned: Boolean = false,
        /**
         * Where it is temporal arithmetic of a side only the row tells the kind of, in a statement that writes, whose test of that
         * kind ([SqlCypherCompiler]'s `temporalRowTested`) the statement fails where it holds: what it is wherever the statement
         * goes on past the test ([RowTested]). Arithmetic around it doesn't test it again for a kind this rules out, so a chain of
         * durations added to and taken from a property tests the property, not each sum again, which read the whole chain below
         * it and grew the statement with the square of its length (liberation-data/drivine-cypher-spec#608).
         */
        val rowTested: RowTested? = null,
        /**
         * Where a variable holds it, a `WITH`'s, a `CALL`'s `RETURN`'s or a row's a write carries on, and it is built of nodes and
         * relationships alone ([SqlCypherCompiler]'s `entityShape`): what it is built as, outermost first, each `L` a list and each
         * `M` a map, around `""`, a node or a relationship, or `*`, a null written. `{key: collect(n)}` is `ML`, and `m.key[0]` of it
         * a node. A `DELETE` deletes such a value by its token ([held]) where it is a node or a relationship, and refuses any other value
         * as not compiled yet. Null where it may hold any other value, as `[n, 1]` and `head(collect(n))` may, and in a statement no
         * `DELETE` of which takes an expression, where it isn't read (`holdsIdentities`).
         */
        val entityShape: String? = null,
        /**
         * Whether it may hold a node or a relationship whose token ([held]) it doesn't carry: any value compiled of an expression that may
         * be or hold one (SqlCypherCompiler's `mayHoldEntity`) with no token, or with one built of such a part
         * (`withIdentityHeld`); and an item an `UNWIND`, a comprehension, a
         * quantifier or a `reduce()` binds of a list that holds one so, and its accumulator. Held as its properties, such a node is a
         * map to the SQL, so `toString()` of it, which writes a node by its labels, refuses it by name
         * (liberation-data/drivine-cypher-spec#899). Nothing else is compiled by it.
         */
        val entitiesHeld: Boolean = false,
        /**
         * Whether Neo4j types it as a map though the statement doesn't write one ([known]): a map projection or `properties()`, or
         * a variable a `WITH`, a `CALL`'s `RETURN` or a `UNION` binds to one, or an `UNWIND` of a list written of maps alone.
         * `toString()` of it writes it entry by entry as it runs, as Neo4j writes a map, where it gave the store's JSON text
         * (liberation-data/drivine-cypher-spec#899, #301). Nothing else is compiled by it.
         */
        val mapTyped: Boolean = false,
    ) : Value

    /**
     * Where a value may hold a node's or a relationship's token (liberation-data/drivine-cypher-spec#931): [self], the value
     * itself may be one; [items], where it is a list, what its items may hold; [entries], where it is a map, what its entries
     * may hold. A token is a map of one key, [NODE] or [RELATIONSHIP], to the id, or [PATH] to a path's ids: no map a user writes
     * or is given spells it, as a user's key that begins with `$` is held with another `$` before it
     * ([org.drivine.cypher.store.ValueLayout.escape]). With [path], a token here may be a path's (liberation-data/drivine-cypher-spec#163):
     * no value that may hold one is given to a caller ([paths]), as a path is no value drivine gives alike on each store yet.
     */
    data class Held(val self: Boolean = false, val items: Held? = null, val entries: Held? = null, val path: Boolean = false) {
        /** What either of this and [other] may hold. */
        infix fun or(other: Held?): Held = if (other == null) this else Held(
            self || other.self,
            items?.let { it or other.items } ?: other.items,
            entries?.let { it or other.entries } ?: other.entries,
            path || other.path,
        )

        /** How deep a token may be in it: 0 the value itself. */
        val depth: Int get() = maxOf(if (self) 0 else -1, (items?.depth ?: -2) + 1, (entries?.depth ?: -2) + 1)

        /** Whether a path's token may be anywhere in it ([path]). */
        val paths: Boolean get() = path || items?.paths == true || entries?.paths == true

        companion object {
            /** The key a node's token holds its id at. */
            const val NODE = "\$n"

            /** The key a relationship's token holds its id at. */
            const val RELATIONSHIP = "\$r"

            /** The key a path's token holds its ids at: `{"n": [the nodes' ids], "e": [the relationships']}`, in the path's order. */
            const val PATH = "\$p"

            /** A path itself. */
            val PATH_TOKEN = Held(self = true, path = true)

            /** A node or a relationship itself. */
            val TOKEN = Held(self = true)

            /** A list of nodes or relationships. */
            val TOKENS = Held(items = TOKEN)

            /** What a value built of [parts] may hold: null where none of them holds a token. */
            fun of(parts: List<Held?>): Held? = parts.filterNotNull().takeIf { it.isNotEmpty() }?.reduce { a, b -> a or b }

            /** A value that may hold a token at any depth up to [depth], as one `reduce()` builds: in lists and maps alike. */
            fun anyDepth(depth: Int = 3, path: Boolean = false): Held =
                if (depth == 0) TOKEN.copy(path = path) else anyDepth(depth - 1, path).let { inner -> Held(self = true, items = inner, entries = inner, path = path) }
        }
    }

    /**
     * What temporal arithmetic of a side only the row tells the kind of is, in a statement that writes, past its test (see
     * [Json.rowTested]): [TEMPORAL], a temporal value or null, as `n.d - duration('P1D')` is, the property a temporal value
     * there; [SUMMED], a temporal value, a text, a list or null, as `n.d + duration('P1D')` is, which adds a duration to a text
     * or a list as Cypher does.
     */
    enum class RowTested { TEMPORAL, SUMMED }

    /** A kind of value the statement writes: see [Json.known]. [noun] names a value of it, as a message does. */
    enum class Known(val noun: String) {
        INTEGER("an integer"), FLOAT("a float"), TEXT("a text"), BOOLEAN("a truth value"), LIST("a list"), MAP("a map");

        companion object {
            /** The kind of the literal [value], as the reader gives it: null for null. */
            fun of(value: Any?): Known? = when (value) {
                is Long, is Int -> INTEGER
                is Double, is Float -> FLOAT
                is String -> TEXT
                is Boolean -> BOOLEAN
                else -> null
            }
        }
    }

    /**
     * The kind Neo4j types every item of a list as, where it types the list narrower than `List<Any>` (see [Json.itemsKnown]): an
     * integer and a float are both numbers, as Neo4j 2026.10 refused `toString([1, 2.5])` as it refused `toString([1, 2])`; a map, a
     * node and a relationship are all [MAP], as `[n, r]` and `[n, {a: 1}]` were refused as `[{a: 1}, {b: 2}]` was; [TEMPORAL] is of temporal values of one kind, as
     * `[date(…)]`, known from the value compiled ([Json.items]); and [ONE] is of a kind it doesn't name here, as
     * `collect()` of a property or a pattern comprehension, which Neo4j types as a list of one kind or another, never of any, or
     * a `UNION`'s column whose queries give lists of two kinds ([SqlCypherCompiler]'s `unionItems`).
     */
    enum class Items { NUMBER, TEXT, BOOLEAN, LIST, MAP, TEMPORAL, ONE }

    /** A truth value: SQL's boolean, with its null for Cypher's. */
    data class Bool(val sql: String) : Value

    /**
     * A node: the columns of its row. With [deletable], it is read from the rows a statement carries past a `DELETE`, which
     * may have deleted it: [nid] is then the id the row holds, and its other columns null where its row is gone, so it is
     * still bound, as Neo4j keeps it bound, and a read of it can tell it was deleted (drivine4j#420).
     */
    data class Node(val nid: String, val labels: String, val props: String, val stamp: String, val deletable: Boolean = false) : Value

    /**
     * A relationship: the columns of its row. With [deletable], as a [Node]'s: [eid] is the id the row holds, and [type]
     * the type it holds beside it where the statement reads `type()` or returns, so `type()` of one deleted is still its
     * type, whether the statement made it or found it (drivine4j#427, liberation-data/drivine-cypher-spec#899).
     */
    data class Relationship(
        val eid: String, val src: String, val dst: String, val type: String, val props: String, val deletable: Boolean = false,
    ) : Value

    /**
     * A list of nodes, or with [relationships] of relationships: [ids], the JSON list of their ids, in order. It is
     * given as their properties, and read as the nodes or relationships themselves where it is unwound, so a write
     * reaches them, and where it is compared, indexed, searched with `IN` or iterated, so they compare by their ids.
     * Where `collect` gathers it, [gathered] is the JSON list of their properties, gathered beside the ids, for
     * a store reads no aggregate of the query it is in from a subquery. With [flat], it is known to hold no null: see [Json.flat].
     */
    data class Entities(val ids: String, val relationships: Boolean, val gathered: String? = null, val flat: Boolean = false) : Value

    /** A path: the ids of its nodes, and of its relationships, in the order the pattern names them. */
    data class Path(val nids: String, val eids: String) : Value
}
