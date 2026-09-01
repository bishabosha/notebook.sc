# Use case: Analysis and operations over financial data

Goal: convert a real application for tracking finances to replace its UI (and CLI) with notebook.

Hypothesis: Instead of `Seq[MyCaseClass]` with a separate `case class` per kind of data,
a dataframe based on typed columns (e.g. Named Tuple types) should make generic algorithms easier to represent.
Instead of bespoke web UI, specialised scripts, and custom data formatters - use widgets in notebook UI for input and control, and notebook display for exploration.
By converting a real system to use notebooks to present dashboards and
perform management tasks, it will motivate necessary functionality to be built to fit the workload and demands of real data.

This document records those broad ideas from the project that drove notebook and dataframe design.

## Domain Requirements

- **Messy real-world inputs**: bank and broker export data in vendor-specific
  dialects (no universal CSV format), or even PDF statements
  needing table reconstruction; motivating data exploration helpers.
- **Content-addressed row ids**: extracted data must be serialisable, and identifiable
  independent of its source document. Derived data may be stored separately and
  later joined.
- **Categorisation rules need human review**: human needs to review raw unprocessed data
  to create rules for categorisation; motivating interactive input widgets.
- **Aggregated reports**: per month categorisation totals, running
  balances, currency conversion; motivating dataframe verbs for computation.
- **Scala-CLI integration**: the notebook acts as a frontend for a library built with
  Scala CLI; motivating the BSP integration for a simpler workflow. More long term goal would be kernel notification when classpath is stale.

## Notebook features motivated

- **`DisplayValue.Html`** (sandboxed iframe escape hatch) the minimum to render an
  existing app's HTML reports inline. Note: as an escape hatch, it is not well
  integrated with DAG.
- **`DisplayValue.Chart` & `dataframe.plot`** makes it simpler to display
  dataframes with aggregated data, no bespoke HTML needed.
- **Widgets, forms, reactive vars** (TODO §2) For human classification of
  patterns in data, notebook required text inputs, selects,
  and atomic form-submission/button-press.
- **Real-time cascade latency** Widgets should see re-computation landing ASAP.

## Dataframe features motivated

The full version-by-version changelog is `dataframe/README.md`.

Here is a summary of changes motivated by the project:

1. **Basic aggregation, data reading** (0.1.7–0.1.11):
   row `filter`, multi-column `groupBy`,
   `sum`/`mean`/`min`/`max`, deterministic group ordering,
   `BigDecimal`/`YearMonth` instances, the CSV layer (vendor-dialect
   formats + `CSV.sniff` schema exploration), `distinctOn`, `rename`,
   joins, and the `df.plot` bridge.
2. **Windowed and row-level ops** (0.1.12–0.1.14): `withScan` running
   columns, `withUnpacked` (split an expression into multiple columns),
   whole-row expressions,
   composite-key joins, `partition`, `requireRows`, `occurrence`,
   inferred-input `mapN`.
3. **The expression engine** (0.1.15+): MVP for optimised kernels:
   reified operator AST with single column optimised operations.
4. **common vocabulary** (0.1.20–0.1.21, breaking): infix operators,
   recognisable verbs (from other dataframe libraries, with some renames).
5. **more aggregation verbs and chart animation** (0.1.22–0.1.24):
   `crossJoin`, density-agnostic `concat`, and `df.plot.animate`.