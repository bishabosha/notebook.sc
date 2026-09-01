# dataframe (vendored)

Inlined sources of [dataframe-nt](https://github.com/bishabosha/scalar-2025)
(`~/workspace/scalar-2025/dataframe`), kept in sync by hand so the notebook can
iterate on the library alongside its display integration. Improvements made
here should flow back upstream. Licensed Apache-2.0, same as upstream (and as
this repository — see the root `LICENSE`).

Vendored at upstream version 0.1.15 (Scala 3.8, no experimental
features): adds row `filter`, multi-column `groupBy`, `sum`/`mean`/`min`/`max`
aggregations, deterministic (first-occurrence) group ordering,
`BigDecimal`/`YearMonth` instances, CSV sniffing (`CSV.sniff`), blank-cell
parsers (`Option`/`orBlank`), the relational ops `distinctOn`/`distinct`,
`rename`, `join`/`leftJoinDefault`, and the typed plotting bridge `df.plot`
(`line`/`bar`/`area`/`point` from column refs → a Vega-Lite spec in
`VegaChart`; series fold into "Other" past the 8-slot palette).

0.1.12 adds the windowed/row-level ops that keep the fincalc pipeline inside
the frame world: `GroupBy.groups` (ordered (key, frame) traversal),
`withScan`/`DataFrame.scan` (running columns: balances, prefix sums),
`withUnpacked` (one expression producing a named tuple, splatted into
columns), `DataFrame.row` (the whole row as a named-tuple expression, e.g.
row hashes), composite-key `join`/`leftJoinDefault` (two key columns),
`first`/`last` aggregations, and `fun` arities 4–5.

0.1.13 is the ceremony/efficiency batch: `select` (projection + rename +
derivation in one verb; plain col refs are zero-copy), expression operators
(`===`/`!==`/`<`/`>=`/`&&`/`||`/`!`/`map`/`isIn`/`containsSubstring`/
`startsWith`/`isEmpty`/`nonEmpty` — no more `fun((s: String) => …)` for the
common cases), whole-frame `aggregate` returning values directly (with
`count`), `cumSum`, multi-column `sort` + `sortDesc` (the `descending` flag
is gone: same-arity overloads broke `col` given-injection and a default arg
on a def receiver crashed dotc 3.8), `toVector`, and `writeCSV` with
`DFCSVWriter` duals of the parsers (round-trips through `readCSV`; `Option`
writes blank). Composite keys in `join`/`groupBy`/`distinctOn` now allocate a
bare value/small tuple per row instead of a `List`.

0.1.14: `map2`/`map3` on expr tuples (input types inferred from the columns
— retires most annotated `fun((a: A, b: B) => …)` lambdas), `partition`
(both sides of a predicate in one pass, named-tuple result), `requireRows`
(row-level invariants that throw naming the failing row — no more asserts
smuggled into value functions), `occurrence` (1-based per-value running
count, the same-day-transaction disambiguator), and `headOption`.

0.1.15 begins the plan-visible expression engine: the comparison/logic
operators now build reified AST nodes (`Cmp`/`Equality`/`And`/`Or`/`Not` +
`Lit`) instead of opaque closures, and predicate evaluation (`filter`/
`partition`/`requireRows`) compiles them into per-column primitive kernels
(`evalMask`) with a monomorphic index-`gather` replacing the reflective
generic row copy under every materializer. Measured on 1M rows: Int filter
14.3 → 3.1 ns/row. `fun`/`map`/`mapN` remain the opaque escape hatch on the
interpreted per-row path (fine for boxed domains: BigDecimal aggregation is
within 2x of a hand loop; the gap is 10-70x only on primitive columns).
Next steps recorded in the notebook TODO: reify arithmetic, batch-compute
`select`/`withComputed`, and ultimately stage expression trees through the
resident compiler.

0.1.16 drops the 3.6-era compat layer from `TupleUtils`: the
`Mirror.ProductOf` bridge given for named tuples (Scala 3.8 synthesizes
named-tuple mirrors natively), the `Summoned` opaque helper, and the unused
`Strings`/`UpperBounded`/`SubLabels`/`LookupName` type machinery. No user
code changes beyond deleting `import TupleUtils.{given scala.deriving.Mirror}`
— the type-level helpers that back the public API (`FilterNames`, `Project`,
rename/join schema types) are unchanged.

0.1.17: `lit(v)` — a plan-visible constant column (the reified `Lit` node;
`fun(v)` hid the constant in a splice) — and `map4`/`map5` completing the
inferred-input mapN family. fincalc's last two annotated `fun` lambdas (the
5-ary id hashes) are now inferred `map5` calls, and every constant column
(`kind = lit(Token.toString)`, `category = lit("")`, chart series labels)
reads as data instead of a nullary function splice.

0.1.18 closes the frame-exit gaps: `values(expr)` extracts one expression's
column as a `Vector` with no row materialisation (`df.values(col.kind)`,
`df.values(row.map(render))` — a separate verb, not a `toVector` overload,
because overload resolution breaks `col` given-injection), `reverse` (row
order flipped via index gather — latest-first traversal of a sorted frame),
`lastOption` (built from a shared single-row builder, not a full-frame
gather), and `foreach` (so `for row <- df do …` iterates frames directly).

0.1.19: `values` returns `IndexedSeq` and inspects its expression — a bare
`col` ref on a dense column is O(1) (the backing array wrapped as an
immutable `ArraySeq` view, primitives included), a sparse column is one
inflating pass, and only genuine computed expressions pay the per-row
evaluation into a `Vector`.

0.1.20 (breaking): every binary expression helper now takes an `Expr` rhs —
a literal is written explicitly as `lit(v)` (`col.name === lit("rent")`,
`col.date > lit(cutoff)`), and a second column needs no extra API
(`col.date > col.seedDate`). `=!=` is renamed `!==` (note: it parses at
assignment precedence, so parenthesise inside `&&`/`||` chains). New in the
same batch: reified arithmetic (`+`/`-`/`*`/unary minus build plan-visible
`Arith` nodes — `amount = col.credit - col.debit`), `leftJoin` (right
columns arrive as `Option`, `None` on no match) with expression-level
`orElse`/`getOrElse` coalescing, `concat(sep)(exprs*)` for string labels,
`DataFrame.of(rows*)`/`DataFrame.empty[T]` frame literals,
`GroupBy.transform` (map groups, merge in group order, empty-safe), and
`withScanBy(key, scans)` — scans folded independently per key value, SQL's
`OVER (PARTITION BY ...)`. The dead `ColRef.*` tuple-lift sugar is removed
(write `columns(Tuple1(col.x))` for a single column).

0.1.21 (breaking) aligns the vocabulary with the pandas/polars/Spark
mainstream where our name was a trap or an outlier, and folds one redundant
verb away:

- `merge` -> `concat` (pandas/polars `concat`, Spark `union`). The old name
  was actively dangerous: pandas `merge` is a JOIN.
- `withComputed` -> `withColumns` (polars `with_columns`, Spark
  `withColumn`). A top-level `lit(v)` entry now builds an RLE-sparse column
  (one cell, not `len` copies) — which made `withValue` redundant: it is
  gone, `withColumns((kind = lit(k)))` is the same thing, plan-visible.
- string `concat` -> `concatStr` (polars `concat_str`), freeing the frame
  verb name.
- `head(n)` / `tail(n)` frame slices (pandas/polars).

Reviewed against the same yardstick and deliberately KEPT as-is:
`distinctOn` (it is exactly postgres `DISTINCT ON` — first row per key in
frame order; polars `unique` and Spark `dropDuplicates` don't promise
which row survives); `sort`/`sortDesc` as separate verbs (a `descending`
flag crashes dotc 3.8 default-arg lifting on def receivers, and same-arity
overloads break `col` given-injection); `leftJoinDefault` (join +
fill-defaults in one pass — two verbs in every mainstream API);
`withUnpacked` (shaped around an expression producing a named tuple, not a
struct column, so polars' `unnest` name would mislead); `materialiseRows`
(the name is the cost warning `collect`/`iter_rows` don't give);
`requireRows`, `occurrence`, `values`, `fun`/`mapN` (no mainstream analog
or deliberately Scala-shaped); `columns` (projection without restating
names — polars select-by-name, but typed); `of`/`from`/`column`
(constructors all pull weight: varargs literals, iterables, single-column).

0.1.22: `crossJoin` (Spark `crossJoin`, polars `join(how="cross")`) —
left-major cartesian product. With a distinct-values axis frame on the
right it composes into per-group axis completion:
`kinds.crossJoin(months).leftJoinDefault(aggs, col.kind, col.month, defs)`
— chosen over a bespoke `complete` verb precisely because the mainstream
primitive plus existing verbs covers it.

0.1.23: `concat` treats column density (dense array vs RLE-sparse) as
REPRESENTATION, not schema — mixed-density siblings concat by inflating
the sparse side (a `lit`-built column meets a computed one all the time
after 0.1.21). Also: the schema-mismatch failure now reports both sides'
columns instead of a bare "requirement failed".

0.1.24: `df.plot.animate(over = col.phase, fps)` — looping charts with
zero recomputation: rows for EVERY value of the animated column ship
once, the spec filters on a param, and a `usermeta.animate` marker tells
the display layer to step the param on a timer (the notebook's ChartView
does; a standalone page needs three lines of view-API script).
Quantitative axes are pinned to the whole column's extent so frames
don't re-scale. The fps-less overload runs at 20fps — a default arg
would crash dotc 3.8 on def receivers.
