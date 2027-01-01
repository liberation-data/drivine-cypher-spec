# Derived copies on the SQL stores

A design note for #985. Three things Drivine keeps beside a node's properties have the same shape. Each is computed from the properties by the module's own function, kept as they change, stamped in the catalog with the version of what computed it, and read by a query in place of working it out for each row. This note puts the three side by side, names where each differs from the common shape, proposes one mechanism, and ends with a recommendation.

## The common shape

A **derived copy** of an item (a label and its properties) has these parts:

1. **Target.** Where the copy lives: inside the node's `props`, or in a table beside the node table, keyed by `nid`.
2. **Derivation.** The module's function that makes the copy from the properties. It has a version.
3. **Keeping.** How a write keeps the copy current. Either the writer derives it in its own statement (synchronous), or a plain-SQL trigger queues the node's `nid` in `<target>_q`, and a catch-up derives the queued nodes later (deferred).
4. **Catch-up.** Where keeping is deferred: the statements that derive what the queue holds, then empty it. A library runs them before a read.
5. **Stamp.** The catalog record of the item says the version of the derivation its copies were made by.
6. **Heal.** Where the stamp isn't the current version, every copy is derived again and the record restamped.
7. **Read path.** What a query reads: the copy where it's current, and something that is still right where it isn't.
8. **Removal.** What drops the copy, its queue and its triggers with the item.

## The three today

| | Casing lower-copies | Full-text side table | Vector side table |
|---|---|---|---|
| Issues | #355, #916, #953, #960 | #834, #940, #959 | #834 |
| Stores | Postgres, Oracle, SQLite | SQLite (Postgres reads a trigram index, Oracle its Oracle Text index) | SQLite (Postgres reads its HNSW index over the expression; Oracle a `VECTOR` side table its own trigger keeps) |
| Target | Inside `props`: `__drivine.lower.<property>` | An FTS5 table `<g>_t2_…`, its vocabulary `…_v`, and a row of the label's statistics | A table `<g>_v2_…` of `(nid, embedding BLOB)` |
| Derivation | `<g>_lower` / `drivine_lower`: the module's Unicode tables | `drivine_fts_words`: the module's tokenizer | `drivine_vector_pack`: float32, little-endian |
| Keeping | Synchronous, by Drivine's writer: Postgres's `<g>_lowered` write function, each library's Oracle write block, each library's save | Deferred: plain-SQL triggers queue the node; the statistics row is kept by the triggers at once | Deferred: plain-SQL triggers queue the node; a Drivine connection packs it in the same statement (`vectorPackers`, a temp trigger on the queue) |
| Catch-up | None: there's no queue | `fullTextCatchUp`, before a search | `vectorCatchUp`, before a search |
| Stamp | `LOWER_COPY` record, `details.lowering` = `LowerCopies.LOWERING` | The index's record, `details.words` = `SearchText.tablesVersion` | None beyond the record's form: the packing is fixed by form 3 |
| Heal | An ensure fills in again the copies whose record isn't current, rewriting only those that differ | The search plan's `behind` sees a stale stamp, and its catch-up queues every node of the label and restamps (#940) | None needed yet; a new packing would be a new form, and the index is made again |
| Read path where not current | A lookup lowers the property itself where the record isn't current | Where catch-up can't run (a read-only or busy connection), the library plans the search again without the FTS5 table and reads each node | The search reads the side table for nodes it holds and each queued node's JSON, in one statement: right without catch-up |
| A write Drivine didn't make (plain `sqlite3`, or an earlier version) | Not kept. On SQLite and Oracle the copy goes stale under a current record, and a lookup misses the node (documented; Postgres heals by layout) | Queued by the triggers, caught up | Queued by the triggers, caught up |
| Removal | The index over the copies is dropped (`plans.yaml` 25g); the copies stay in `props` | Triggers, tables and the statistics row; a table dropped by hand fails writes of the label until an ensure (#986) | Triggers and tables; the same hand-drop caveat |

### Where they differ, and why it matters

- **Target.** The casing copies live in `props`, so a lookup reads them without a join and every reader of the node carries them. The side tables keep `props` clean but need a join or a second read. Moving a copy between the two is a change to the store layout.
- **Keeping.** Only the deferred instances survive a writer Drivine didn't make. The casing copies are kept by Drivine's writers alone. On SQLite and Oracle a plain or earlier-version write leaves a stale copy under a current stamp, and a lookup by that copy misses the node. That's the one silent wrong answer in the family, known and documented today, and `plans.yaml` 31m pins it as copies "a write that bypassed Drivine left out of step", which a uniqueness constraint over the copies doesn't see until they're filled in again.
- **Stamp.** The casing and full-text copies stamp the version of their derivation, because the module's Unicode tables move with Neo4j's JDK. The vector copy's derivation can't drift, so it stamps nothing.
- **Read path.** Each is right where the copy isn't current, three different ways: lower the property instead, plan again without the copy, or read the source for queued nodes beside the copy. The last is the cheapest. It costs only the queued nodes and needs no second plan.
- **Synchronous derivation.** A plain-SQL trigger can't call a host function, so on SQLite a write Drivine didn't make can only queue. Postgres and Oracle can call the store's own functions in a trigger, so there a copy can always be derived synchronously.

## A unified mechanism

What every instance shares, and the module would own once:

1. **The record.** The item's catalog record holds `{form, derived: {name, version}, object}`: the target's name and the derivation's version. One reader checks it for every kind.
2. **Keeping.** On SQLite, plain-SQL triggers on the node table queue `nid` in `<object>_q` on an insert, an update of `labels` or `props`, or a delete of a node of the label. Each Drivine connection also makes a temp trigger on each queue that derives the node in the same statement, and dequeues it only where it derived a row. This is `vectorPackers` generalized, with its guard: it derives only while the record names that object at that form and version.
3. **Catch-up.** One statement shape: delete the queued nodes' rows, derive from the queue `CROSS JOIN` the nodes where they hold the label, empty the queue. It comes with a `behind` that reads without the write lock, and the library runs both before a read, in one snapshot.
4. **Heal.** Where the record's version isn't the module's, the catch-up queues every node of the label and restamps, as #940 does. No ensure is needed.
5. **Read path.** The copy for nodes not queued, and the derivation from the source for queued ones, in the same statement: right whatever the queue holds.
6. **Removal.** One drop list: triggers, the queue, the target and the record. An ensure makes again what's missing, and a target dropped by hand is unsupported (#986).

Each form plugs in:

- the derivation and its version;
- the target's DDL (a BLOB table, an FTS5 table, a column of copies);
- the read path's use of the copy (a similarity scan, an FTS5 `MATCH`, an equality lookup);
- any figures kept beside it (the full-text statistics).

### Each instance under it

- **Vector:** it already is this mechanism.
- **Full text:** it is this, apart from its read path. Reading the queued nodes' text beside the FTS5 `MATCH` would replace planning again. BM25 needs the label's figures, which the triggers keep current, so the queued nodes can be scored alike. This change would need measuring before it's made.
- **Casing:** this is the only instance that changes. Two ways:
  - **Queue only.** Keep the copies in `props`. Add the plain-SQL queue triggers, and have the catch-up rewrite the queued nodes' copies. This closes the stale-copy hole for writers Drivine didn't make, with no move of storage. The lookup's fallback would join the queue (a node queued is lowered from its property).
  - **Move.** Move the copies to a side table. This also takes them out of `props`, but it's a change to the value layout of every node with a case-insensitive property, and the lookup would need a join. It isn't worth it for casing alone.

## Across the stores

SQLite has all three, and only SQLite needs the queue: no plain-SQL trigger can derive there. On Postgres and Oracle, a store function in a trigger can derive synchronously for every writer, and the store's own indexes already cover full text and vectors. So the mechanism stays SQLite-first. What carries across stores is the record, the stamp and the heal, which the casing copies already share on all three stores. Postgres and Oracle would gain from the shape only by keeping casing copies with a real trigger, in place of each writer keeping them.

## The cost

Any change here is a store contract, read by drivine4j (the reference), Drivine for TypeScript and drivine-python alike:

- **Pins.** A changed create or a changed record moves `store.yaml`'s pins, `schema.yaml`'s and `plans.yaml`'s cases, and the libraries' goldens.
- **Forms.** An existing item made in another form is made again at its next ensure. For a vector index that means packing every node again: about 3 minutes at 300,000 nodes of 1,024 numbers. For a full-text index it means writing every node's words again.
- **Each library:**
  - running each read's `behind` and catch-up (already done for vector and full text);
  - running the per-connection derivers (`vectorPackers`, generalized);
  - healing on a stale stamp;
  - for casing, the queue triggers and a catch-up before a lookup.
- **Size.**
  - Generalizing the record and the per-connection derivers, and moving full text's read path: about two pull requests in the module, then one port in each library.
  - The casing queue: one more pull request in the module and one port each.

## Recommendation

Don't build the general mechanism as one piece now. Do three things:

1. **Adopt this shape as the contract for the next derived copy** (int8 vectors, normalized text, parsed numbers). It gets a queue, plain-SQL triggers, a catch-up, a version stamp, a heal by re-queueing, a read path right whatever the queue holds, and a per-connection deriver. Nothing new to decide, and no change to the three that work.
2. **Close the one wrong answer the comparison shows.** Casing copies on SQLite and Oracle go stale under a current stamp when a writer Drivine didn't make changes the property. Add the queue triggers and a catch-up for the copies (the "queue only" option above). That's one module PR and three small ports, with no layout change. It's the change with a correctness payoff.
3. **Leave full text's read path as it is.** Planning again without the FTS5 table is right, and slow only on a connection that can't catch up. Revisit it with measurements if that case shows up in use.

Unify the rest, meaning one record kind and one generic deriver, when a fourth form arrives and the third pattern of code would otherwise be written again.
