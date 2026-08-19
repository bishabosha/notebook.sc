# dataframe (vendored)

Inlined sources of [dataframe-nt](https://github.com/bishabosha/scalar-2025)
(`~/workspace/scalar-2025/dataframe`), kept in sync by hand so the notebook can
iterate on the library alongside its display integration. Improvements made
here should flow back upstream.

Vendored at upstream version 0.1.7-SNAPSHOT (Scala 3.8, no experimental
features): adds row `filter`, multi-column `groupBy`, `sum`/`mean`/`min`/`max`
aggregations, deterministic (first-occurrence) group ordering, and
`BigDecimal`/`YearMonth` instances.
