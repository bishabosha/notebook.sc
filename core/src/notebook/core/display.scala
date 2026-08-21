package notebook.core

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

/** Wire schema for visualising evaluated values. The kernel renders JVM values
  * into this tree (structured values follow scala-object-notation shapes;
  * collections of records collapse into the tabular case) and the UI renders
  * it without any knowledge of the original classes.
  */
enum DisplayValue:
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

  /** Tabular data: collections of records, dataframes. */
  case Table(columns: Vector[TableColumn], rows: Vector[Vector[String]], totalRows: Int)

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

final case class TableColumn(name: String, tpe: String)

object DisplayValue:
  given codec: JsonValueCodec[DisplayValue] =
    JsonCodecMaker.make(CodecMakerConfig.withAllowRecursiveTypes(true))

  def struct(tpe: String, fields: Seq[(String, DisplayValue)]): DisplayValue =
    Struct(tpe, fields.map(_._1).toVector, fields.map(_._2).toVector)
