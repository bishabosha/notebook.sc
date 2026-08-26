# dataframe (vendored)

Inlined sources of [dataframe-nt](https://github.com/bishabosha/scalar-2025)
(`~/workspace/scalar-2025/dataframe`), kept in sync by hand so the notebook can
iterate on the library alongside its display integration. Improvements made
here should flow back upstream.

Vendored at upstream version 0.1.12 (Scala 3.8, no experimental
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
