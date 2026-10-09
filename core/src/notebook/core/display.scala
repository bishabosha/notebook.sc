package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

/** Wire schema for visualising evaluated values. The kernel renders JVM values
  * into this tree (structured values follow scala-object-notation shapes;
  * collections of records collapse into the tabular case) and the UI renders
  * it without any knowledge of the original classes.
  */
enum DisplayValue:
  // ORDER MATTERS for the jsoniter macro (2.40/2.41 on Scala 3.8): past 8
  // cases it hoists Table's empty-collection defaults into `val`s, and any
  // case decoder that recurses into DisplayValue (Struct, Sequence,
  // Extension) emitted BEFORE those vals is a forward reference across a
  // val ("forward reference to d0 extends over the definition of c15").
  // Table first keeps the vals ahead of every recursive reference.
  // Discriminators are by name, so ordinals carry no wire meaning.

  /** Tabular data: collections of records, dataframes. */
  case Table(columns: Vector[TableColumn], rows: Vector[Vector[String]], totalRows: Int)

  /** A scalar value: numbers, strings, or anything rendered via toString. */
  case Atom(tpe: String, repr: String)

  /** A record-like value (case class / named tuple / object graph). `names`
    * and `values` are parallel vectors; a nested field-record type here would
    * trip jsoniter codegen on mutually recursive ADTs (Scala 3.8).
    */
  case Struct(tpe: String, names: Vector[String], values: Vector[DisplayValue])

  /** A homogeneous collection that is not table-shaped. `total` is the full
    * collection size when known (-1 otherwise); `items` may be a prefix.
    */
  case Sequence(tpe: String, items: Vector[DisplayValue], truncated: Boolean, total: Int = -1)


  /** Rendered text/markdown, e.g. for text cells or println output. */
  case Markup(text: String)

  /** A chart as a Vega-Lite specification (JSON text, data inlined). The
    * semantic chart case: declarative data the frontend renders with its own
    * vendored renderer and theme — no script, unlike [[Html]].
    */
  case Chart(spec: String)

  /** Foreign, self-contained HTML (library-emitted pages, e.g. chart reports).
    * The escape hatch of the display vocabulary: frontends must quarantine it
    * (sandboxed iframe, no same-origin), and it is excluded from slicing and
    * inspection. Prefer the semantic cases wherever they can express the value.
    */
  case Html(page: String)

  /** An evaluation failure. */
  case Failure(message: String, stack: Vector[String])

  /** A plugin-rendered value (TODO §8, tier 0): `kind` names the renderer as
    * `"<pluginId>/<name>"` (see [[Plugins]]), `payload` is the JSON document
    * it receives. `fallback` is load-bearing — it is what caches, exports,
    * and frontends without the plugin (or whose plugin failed to load)
    * render. A frontend must never fail on an unknown kind.
    */
  case Extension(kind: String, payload: String, fallback: DisplayValue)

final case class TableColumn(name: String, tpe: String)

object DisplayValue:
  given codec: JsonValueCodec[DisplayValue] =
    JsonCodecMaker.make(CodecMakerConfig.withAllowRecursiveTypes(true))

  def struct(tpe: String, fields: Seq[(String, DisplayValue)]): DisplayValue =
    Struct(tpe, fields.map(_._1).toVector, fields.map(_._2).toVector)
