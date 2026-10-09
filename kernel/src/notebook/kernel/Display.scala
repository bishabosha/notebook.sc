package notebook.kernel

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, writeToString}

import notebook.core.{DisplayValue, Plugins}

/** A value displayed by a frontend plugin (TODO §8, tier 0): `kind` is
  * `"<pluginId>/<name>"`, `payload` the JSON document the plugin's `mount`
  * receives, `fallback` what renders wherever the plugin is unavailable
  * (unknown kind, failed load, caches, exports). Make it a cell's trailing
  * expression (or bind it) and it displays like any other value.
  */
final case class Extension(kind: String, payload: String, fallback: DisplayValue)

object Extension:
  given ValueDisplay[Extension] with
    def display(value: Extension): DisplayValue =
      DisplayValue.Extension(value.kind, value.payload, value.fallback)

/** Cell-facing constructors for plugin displays.
  * {{{
  * Display.extension("potions/swatch", """{"r":200,"g":40,"b":90}""")
  * Display.extensionOf("potions/swatch", Rgb(200, 40, 90)) // via a JsonValueCodec[Rgb]
  * }}}
  */
object Display:

  /** From raw JSON. The default fallback shows the JSON itself. */
  def extension(kind: String, payloadJson: String): Extension =
    Display.extension(kind, payloadJson, DisplayValue.Atom(s"Extension[$kind]", payloadJson))

  /** From raw JSON with an explicit fallback value (rendered like any value). */
  def extension(kind: String, payloadJson: String, fallback: Any): Extension =
    checkKind(kind)
    require(Plugins.isJson(payloadJson), s"extension '$kind': payload is not well-formed JSON")
    val fb = fallback match
      case dv: DisplayValue => dv
      case other            => Render(other)
    Extension(kind, payloadJson, fb)

  /** From a typed value through its JSON codec; the fallback is the value's
    * ordinary display.
    */
  def extensionOf[T](kind: String, value: T)(using codec: JsonValueCodec[T]): Extension =
    Display.extension(kind, writeToString(value), Render(value))

  private[kernel] def checkKind(kind: String): Unit =
    require(
      Plugins.parseKind(kind).isDefined,
      s"plugin kind must look like \"<pluginId>/<name>\" (id: ${Plugins.IdPattern}): '$kind'"
    )
