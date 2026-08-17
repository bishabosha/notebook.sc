package notebook.ui

import scala.concurrent.Future
import scala.scalajs.js
import scala.scalajs.js.annotation.JSImport
import scala.scalajs.js.JSConverters.*
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

import com.raquo.laminar.api.L.*
import org.scalajs.dom

import notebook.core.*

/** The vendored single-file CodeMirror 6 bundle (see ui/vendor/README.md),
  * served at /vendor/codemirror.js. Accessed dynamically; the typed surface
  * lives in [[Editor]].
  */
@js.native
@JSImport("/vendor/codemirror.js", JSImport.Namespace)
private object CMBundle extends js.Object

/** CodeMirror editor for code cells: Scala syntax highlighting plus
  * presentation-compiler features — error squiggles (linter), completions
  * (autocompletion override) and hovers (hoverTooltip) — all backed by the
  * server API.
  */
object Editor:

  private lazy val cm = CMBundle.asInstanceOf[js.Dynamic]

  final class Handle(private[Editor] val view: js.Dynamic):
    def source: String = view.state.doc.toString.asInstanceOf[String]
    def destroy(): Unit = view.destroy()

  def create(
      parent: dom.Element,
      cellId: CellId,
      initialSource: String,
      sourceVar: Var[String],
      onRun: () => Unit,
      onBlur: String => Unit
  ): Handle =
    val runBinding = js.Dynamic.literal(
      key = "Ctrl-Enter",
      mac = "Cmd-Enter",
      run = ((_: js.Dynamic) => { onRun(); true }): js.Function1[js.Dynamic, Boolean]
    )

    val updateListener = cm.EditorView.updateListener.of {
      ((update: js.Dynamic) => {
        if update.docChanged.asInstanceOf[Boolean] then
          sourceVar.set(update.state.doc.toString.asInstanceOf[String])
        if update.focusChanged.asInstanceOf[Boolean]
          && !update.view.hasFocus.asInstanceOf[Boolean]
        then onBlur(update.state.doc.toString.asInstanceOf[String])
      }): js.Function1[js.Dynamic, Unit]
    }

    val extensions = js.Array[js.Any](
      // MUST precede basicSetup: earlier keymaps win in CodeMirror, and the
      // default keymap binds Mod-Enter to insertBlankLine, which would
      // swallow the run shortcut.
      cm.keymap.of(js.Array[js.Any](runBinding)),
      cm.basicSetup,
      // Render completion/hover/lint tooltips in a body-level container.
      // Left inside the editor DOM, CodeMirror can fall back from fixed to
      // absolute positioning (readMeasure's makeAbsolute check), and the
      // cell's `overflow: hidden` then clips the popup to the cell height.
      cm.tooltips(js.Dynamic.literal(position = "fixed", parent = dom.document.body)),
      cm.StreamLanguage.define(cm.scala),
      cm.keymap.of(js.Array[js.Any](cm.indentWithTab)),
      cm.autocompletion(js.Dynamic.literal("override" -> js.Array(completionSource(cellId)))),
      cm.linter(lintSource(cellId), js.Dynamic.literal(delay = 600)),
      cm.hoverTooltip(hoverSource(cellId)),
      updateListener
    )
    if dom.window.matchMedia("(prefers-color-scheme: dark)").matches then
      extensions.push(cm.oneDark)

    val view = js.Dynamic.newInstance(cm.EditorView)(
      js.Dynamic.literal(doc = initialSource, parent = parent, extensions = extensions)
    )
    Handle(view)

  // --- async sources backed by the presentation compiler ---

  private def completionSource(cellId: CellId): js.Function1[js.Dynamic, js.Any] =
    (context: js.Dynamic) => {
      val word = context.matchBefore(js.RegExp("[A-Za-z0-9_]*"))
      val text = context.state.doc.toString.asInstanceOf[String]
      val pos = context.pos.asInstanceOf[Int]
      val explicit = context.explicit.asInstanceOf[Boolean]
      val from = if word == null then pos else word.from.asInstanceOf[Int]
      val emptyWord = from == pos
      val afterDot = from > 0 && text.charAt(from - 1) == '.'
      if emptyWord && !explicit && !afterDot then null
      else
        ApiClient
          .complete(cellId, text, pos)
          .map { resp =>
            js.Dynamic.literal(
              from = from,
              options = resp.items.map { item =>
                js.Dynamic.literal(
                  label = item.insert,
                  detail = signatureOf(item),
                  `type` = cmKind(item.kind)
                )
              }.toJSArray
            ): js.Any
          }
          .recover { case _ => null: js.Any }
          .toJSPromise
    }

  private def lintSource(cellId: CellId): js.Function1[js.Dynamic, js.Any] =
    (view: js.Dynamic) => {
      val text = view.state.doc.toString.asInstanceOf[String]
      ApiClient
        .diagnostics(cellId, text)
        .map { resp =>
          resp.items.map { d =>
            val to = if d.to > d.from then d.to else (d.from + 1).min(text.length)
            js.Dynamic.literal(
              from = d.from,
              to = to.max(d.from),
              severity = d.severity,
              message = d.message
            )
          }.toJSArray: js.Any
        }
        .recover { case _ => js.Array[js.Any](): js.Any }
        .toJSPromise
    }

  private def hoverSource(cellId: CellId): js.Function3[js.Dynamic, Int, Int, js.Any] =
    (view: js.Dynamic, pos: Int, _side: Int) => {
      val text = view.state.doc.toString.asInstanceOf[String]
      ApiClient
        .hover(cellId, text, pos)
        .map {
          case HoverResponse(Some(content)) if content.nonEmpty =>
            js.Dynamic.literal(
              pos = pos,
              create = ((_: js.Dynamic) => {
                val el = dom.document.createElement("div")
                el.setAttribute("class", "nb-hover")
                el.textContent = content
                js.Dynamic.literal(dom = el)
              }): js.Function1[js.Dynamic, js.Any]
            ): js.Any
          case _ => null: js.Any
        }
        .recover { case _ => null: js.Any }
        .toJSPromise
    }

  /** e.g. label "toUpperCase(): String", insert "toUpperCase" -> ": String" tail as detail. */
  private def signatureOf(item: CompletionItem): String =
    if item.label.startsWith(item.insert) then item.label.stripPrefix(item.insert)
    else if item.detail.nonEmpty then item.detail
    else item.label

  private def cmKind(kind: String): String = kind.toLowerCase match
    case "method" | "function"          => "method"
    case "field" | "value" | "variable" => "variable"
    case "class" | "struct"             => "class"
    case "interface"                    => "interface"
    case "module"                       => "namespace"
    case "enum" | "enummember"          => "enum"
    case "keyword"                      => "keyword"
    case "property"                     => "property"
    case _                              => "text"
